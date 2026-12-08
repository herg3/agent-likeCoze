package com.szb.agent.admin.core;

import cn.hutool.http.HttpRequest;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.ArrayList;
import java.util.List;

/**
 * DashScope OpenAI 兼容模式文本嵌入模型客户端
 *
 * 背景：阿里云已下线 DashScope 原生文本嵌入端点（/api/v1/services/embeddings/text-embedding/{model}），
 * 无论模型名是否合法，该端点均返回 400 "url error, please check url"。
 * 官方 SDK (spring-ai-alibaba-dashscope) 的 DashScopeEmbeddingModel 仍走原生端点，且请求体为原生格式
 * （input.texts 数组），无法通过 baseUrl 配置切换到兼容端点（兼容端点要求 input 为字符串）。
 * 因此自建轻量客户端，直接调用 OpenAI 兼容端点 /compatible-mode/v1/embeddings。
 *
 * 兼容端点请求体：{"model": "qwen3.7-text-embedding", "input": "文本内容"}
 * 兼容端点响应体：{"data": [{"embedding": [0.1, 0.2, ...], "index": 0}], "usage": {...}}
 */
@Slf4j
public class DashScopeCompatEmbeddingModel implements EmbeddingModel {


    /**
     * DashScope OpenAI 兼容模式文本嵌入端点
     */
    private static final String EMBEDDING_URL = "https://dashscope.aliyuncs.com/compatible-mode/v1/embeddings";

    /**
     * 调用接口所需的 API Key
     */
    private final String apiKey;

    /**
     * 模型名称，例如 qwen3.7-text-embedding
     */
    private final String modelName;

    /**
     * 向量维度缓存：首次真实调用后回填，供 Qdrant 初始化集合 Schema 使用
     */
    private volatile int dimension;

    public DashScopeCompatEmbeddingModel(String apiKey, String modelName) {
        this.apiKey = apiKey;
        this.modelName = modelName;
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        // 逐条文本调用嵌入接口，组装带下标的 Embedding 结果列表
        List<Embedding> embeddings = new ArrayList<>(request.getInstructions().size());
        for (int i = 0; i < request.getInstructions().size(); i++) {
            embeddings.add(new Embedding(embed(request.getInstructions().get(i)), i));
        }
        return new EmbeddingResponse(embeddings);
    }

    @Override
    public float[] embed(Document document) {
        return embed(document.getText());
    }

    @Override
    public float[] embed(String text) {
        // 组装兼容模式请求体：input 为纯字符串
        JSONObject requestBody = JSONUtil.createObj().set("model", modelName).set("input", text);
        String response;
        try {
            // 通过 Hutool 发送 POST 请求，携带 Bearer 鉴权头
            response = HttpRequest.post(EMBEDDING_URL)
                    .header("Authorization", "Bearer " + apiKey)
                    .body(requestBody.toString())
                    .execute()
                    .body();
        } catch (Exception e) {
            // 网络异常或 HTTP 调用失败，统一包装为运行时异常向上抛出
            throw new IllegalStateException("[DashScopeCompatEmbeddingModel][embed] 调用嵌入接口失败", e);
        }
        // 解析响应 JSON，注意核对字段名：data -> embedding
        JSONObject json = JSONUtil.parseObj(response);
        JSONArray data = json.getJSONArray("data");
        if (data == null || data.isEmpty()) {
            // 返回结果为空说明模型名无效或 API Key 无权限，抛出携带原始响应内容的异常便于排查
            throw new IllegalStateException("[DashScopeCompatEmbeddingModel][embed] 嵌入接口返回空结果: " + response);
        }
        JSONArray embeddingArray = data.getJSONObject(0).getJSONArray("embedding");
        float[] vector = new float[embeddingArray.size()];
        for (int i = 0; i < embeddingArray.size(); i++) {
            vector[i] = embeddingArray.getFloat(i);
        }
        // 回填维度缓存
        dimension = vector.length;
        return vector;
    }

    @Override
    public int dimensions() {
        // 双检锁 + 真实调用探测：维度由模型响应决定，避免硬编码导致换模型后维度失真
        if (dimension == 0) {
            synchronized (this) {
                if (dimension == 0) {
                    dimension = embed("维度探测").length;
                }
            }
        }
        return dimension;
    }
}
