package com.szb.agent.admin.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "web-search")
public class WebSearchProperties {

    private boolean enable = true ;
    private String ApiKey;
    private String Url="https://api.bochaai.com/v1/web-search";
}
