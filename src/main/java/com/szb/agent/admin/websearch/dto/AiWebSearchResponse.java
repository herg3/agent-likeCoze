package com.szb.agent.admin.websearch.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.List;

/**
 * 博查 Web Search API v1 响应结构
 *
 * 真实响应结构（与最初实现的顶层 total/lists 假设不符，已按官方文档核对修正）：
 * {
 *   "code": 200, "log_id": "...", "msg": null,
 *   "data": {
 *     "_type": "SearchResponse",
 *     "queryContext": { "originalQuery": "..." },
 *     "webPages": {
 *       "webSearchUrl": "",
 *       "totalEstimatedMatches": 8912791,
 *       "value": [ { "name": "网页标题", "url": "...", "snippet": "...", "summary": "...", "siteIcon": "..." } ],
 *       "someResultsRemoved": true
 *     },
 *     "images": { ... }, "videos": null
 *   }
 * }
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class AiWebSearchResponse {

    /**
     * 响应数据体
     */
    private DataBody data;

    /**
     * 便捷方法：兼容旧调用方的 getTotal()，返回网页总匹配数
     */
    @JsonIgnore
    public Long getTotal() {
        if (data == null || data.getWebPages() == null || data.getWebPages().getTotalEstimatedMatches() == null) {
            return 0L;
        }
        return data.getWebPages().getTotalEstimatedMatches();
    }

    /**
     * 便捷方法：兼容旧调用方的 getLists()，返回网页结果列表
     */
    @JsonIgnore
    public List<WebPage> getLists() {
        if (data == null || data.getWebPages() == null || data.getWebPages().getValue() == null) {
            return List.of();
        }
        return data.getWebPages().getValue();
    }

    /**
     * 响应数据体
     */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DataBody {

        /**
         * 网页搜索结果
         */
        private WebPages webPages;
    }

    /**
     * 网页搜索结果结构
     */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class WebPages {

        /**
         * 总匹配结果数
         */
        private Long totalEstimatedMatches;

        /**
         * 网页结果列表
         */
        private List<WebPage> value;
    }

    /**
     * 网页对象
     */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class WebPage {

        /**
         * 网页标题（博查字段名为 name，@JsonAlias 只在反序列化时生效，序列化输出仍为 title）
         */
        @JsonAlias("name")
        private String title;

        /**
         * 网站图标（博查字段名为 siteIcon，@JsonAlias 只在反序列化时生效，序列化输出仍为 icon）
         */
        @JsonAlias("siteIcon")
        private String icon;

        /**
         * URL
         *
         * 例如说：https://www.alibabagroup.com/document-1752073403914780672
         */
        private String url;

        /**
         * 内容的简短描述
         */
        private String snippet;

        /**
         * 内容的文本摘要（summary=true 时返回）
         */
        private String summary;
    }
}