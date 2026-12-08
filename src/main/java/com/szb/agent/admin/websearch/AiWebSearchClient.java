package com.szb.agent.admin.websearch;

import com.szb.agent.admin.websearch.dto.AiWebSearchRequest;
import com.szb.agent.admin.websearch.dto.AiWebSearchResponse;

public interface AiWebSearchClient {
       AiWebSearchResponse search(AiWebSearchRequest request);
}
