package com.szb.agent.admin.core;

import cn.hutool.http.HttpRequest;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.alibaba.cloud.ai.document.DocumentWithScore;
import com.alibaba.cloud.ai.model.RerankModel;
import com.alibaba.cloud.ai.model.RerankRequest;
import com.alibaba.cloud.ai.model.RerankResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;

import java.util.ArrayList;
import java.util.List;

/**
 * DashScope OpenAI 兼容模式重排模型客户端
 *
 * 背景：阿里云已下线 DashScope 原生重排端点（/api/v1/services/rerank/text-rerank/text-rerank），实测返回 403 AccessDenied。
 * 官方 SDK (spring-ai-alibaba-dashscope) 的 DashScopeRerankModel 仍走原生端点，且不读取数据库配置的模型名（默认 gte-rerank），
 * 无法通过配置切换到兼容端点。因此自建轻量客户端，直接调用 OpenAI 兼容端点 /compatible-api/v1/reranks。
 *
 * 兼容端点请求体：{"model": "qwen3-rerank", "query": "...", "documents": ["...", ...], "top_n": 3, "return_documents": true}
 * 兼容端点响应体：{"results": [{"index": 1, "relevance_score": 0.61, "document": {"text": "..."}}], "usage": {...}}
 * 响应中的 results 已按 relevance_score 从高到低排序。
 */
@Slf4j
public class DashScopeCompatRerankModel implements RerankModel {

    /**
     * DashScope OpenAI 兼容模式重排端点
     */
    private static final String RERANK_URL = "https://dashscope.aliyuncs.com/compatible-api/v1/reranks";

    /**
     * 调用接口所需的 API Key
     */
    private final String apiKey;

    /**
     * 模型名称，例如 qwen3-rerank
     */
    private final String modelName;

    public DashScopeCompatRerankModel(String apiKey, String modelName) {
        this.apiKey = apiKey;
        this.modelName = modelName;
    }

    @Override
    public RerankResponse call(RerankRequest request) {
        String query = request.getQuery();
        List<Document> documents = request.getInstructions();
        // 兼容端点要求 documents 为纯文本数组，逐个取出 Document 的文本内容
        List<String> texts = new ArrayList<>(documents.size());
        for (Document document : documents) {
            texts.add(document.getText());
        }
        // top_n 优先取调用方传入的 options，未配置时默认返回全部文档的排序结果
        Integer topN = null;
        if (request.getOptions() != null) {
            topN = request.getOptions().getTopN();
        }
        if (topN == null) {
            topN = texts.size();
        }
        // 组装兼容模式请求体
        JSONObject requestBody = JSONUtil.createObj()
                .set("model", modelName)
                .set("query", query)
                .set("documents", texts)
                .set("top_n", topN)
                .set("return_documents", true);
        String response;
        try {
            // 通过 Hutool 发送 POST 请求，携带 Bearer 鉴权头
            response = HttpRequest.post(RERANK_URL)
                    .header("Authorization", "Bearer " + apiKey)
                    .body(requestBody.toString())
                    .execute()
                    .body();
        } catch (Exception e) {
            // 网络异常或 HTTP 调用失败，统一包装为运行时异常向上抛出
            throw new IllegalStateException("[DashScopeCompatRerankModel][call] 调用重排接口失败", e);
        }
        // 解析响应 JSON，注意核对字段名：results -> index / relevance_score
        JSONObject json = JSONUtil.parseObj(response);
        JSONArray results = json.getJSONArray("results");
        if (results == null) {
            // 无 results 说明模型名无效或 API Key 无权限，抛出携带原始响应内容的异常便于排查
            throw new IllegalStateException("[DashScopeCompatRerankModel][call] 重排接口返回异常: " + response);
        }
        // 响应已按得分从高到低排序，按 index 映射回原始 Document（保留 metadata）
        List<DocumentWithScore> scoredDocuments = new ArrayList<>(results.size());
        for (int i = 0; i < results.size(); i++) {
            JSONObject result = results.getJSONObject(i);
            int index = result.getInt("index", -1);
            if (index < 0 || index >= documents.size()) {
                // 防御：index 越界说明响应与请求不匹配，跳过该条
                log.warn("[DashScopeCompatRerankModel][call] 响应 index({}) 超出请求文档范围，已跳过", index);
                continue;
            }
            DocumentWithScore documentWithScore = new DocumentWithScore();
            documentWithScore.setDocument(documents.get(index));
            documentWithScore.setScore(result.getDouble("relevance_score", 0.0));
            scoredDocuments.add(documentWithScore);
        }
        return new RerankResponse(scoredDocuments);
    }
}
