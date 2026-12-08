package com.szb.agent.admin.websearch;

import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.http.HttpStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.szb.agent.admin.config.WebSearchProperties;
import com.szb.agent.admin.websearch.dto.AiWebSearchRequest;
import com.szb.agent.admin.websearch.dto.AiWebSearchResponse;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class AiWebSearchClientImpl implements AiWebSearchClient{

    private final ObjectMapper objectMapper;
    private final  WebSearchProperties webSearchProperties;
    @Override
    public AiWebSearchResponse search(AiWebSearchRequest request) {
        long startTime = System.currentTimeMillis();
        String query = request.getQuery();
        log.info("查询参数：{}",query);

        if(query==null||query.isBlank()){
            return buildResponsEmpty();
        }
        try{
            String requestBody=objectMapper.writeValueAsString(request);


            HttpResponse response = HttpRequest.post(webSearchProperties.getUrl())
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + webSearchProperties.getApiKey())
                    .body(requestBody)
                    .timeout(20000)
                    .execute();
            if(response.getStatus()== HttpStatus.HTTP_OK){
                String repbody = response.body();
                if(repbody==null||repbody.isBlank()){
                    log.warn("响应体为空,API返回值200");
                    return buildResponsEmpty();
                }
                AiWebSearchResponse searchResponse = objectMapper.readValue(repbody, AiWebSearchResponse.class);
                long endTime = System.currentTimeMillis();
                long costTime = endTime - startTime;
                log.warn("网络检索花费耗时{}ms,检索条数为{}条",costTime,searchResponse.getTotal());
                return searchResponse;
            }else{
                log.warn("网页检索失败，结果状态为{}",response.getStatus());
                return buildResponsEmpty();
            }

        }catch(Exception e){
            log.error("发生未知错误{}",e);
        }
        return buildResponsEmpty();
    }

    private AiWebSearchResponse buildResponsEmpty(){
        //  返回 data 为空的响应对象：getTotal() 返回 0、getLists() 返回空列表，调用方判空即安全
        return new AiWebSearchResponse();

    }

}
