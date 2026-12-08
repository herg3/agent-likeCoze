package com.szb.agent.admin.tool;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import opennlp.tools.util.BaseToolFactory;
import org.checkerframework.checker.units.qual.C;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.HttpHandler;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

@Slf4j
@Component
public class WeatherToolFunction implements  BaseTool{

    private final RestTemplate restTemplate = new RestTemplate();
    private final ObjectMapper ObjectMapper = new com.fasterxml.jackson.databind.ObjectMapper();
    private static final Map<Integer, String> WEATHER_CODE_MAP = new HashMap<>();


    static {
        WEATHER_CODE_MAP.put(0, "晴朗");
        WEATHER_CODE_MAP.put(1, "主要晴朗");
        WEATHER_CODE_MAP.put(2, "部分多云");
        WEATHER_CODE_MAP.put(3, "阴天");
        WEATHER_CODE_MAP.put(45, "雾");
        WEATHER_CODE_MAP.put(48, "霾/雾");
        WEATHER_CODE_MAP.put(51, "小毛毛雨");
        WEATHER_CODE_MAP.put(53, "中毛毛雨");
        WEATHER_CODE_MAP.put(55, "大毛毛雨");
        WEATHER_CODE_MAP.put(56, "轻度冻毛毛雨");
        WEATHER_CODE_MAP.put(57, "重度冻毛毛雨");
        WEATHER_CODE_MAP.put(61, "小雨");
        WEATHER_CODE_MAP.put(63, "中雨");
        WEATHER_CODE_MAP.put(65, "大雨");
        WEATHER_CODE_MAP.put(66, "轻度冻雨");
        WEATHER_CODE_MAP.put(67, "重度冻雨");
        WEATHER_CODE_MAP.put(71, "小雪");
        WEATHER_CODE_MAP.put(73, "中雪");
        WEATHER_CODE_MAP.put(75, "大雪");
        WEATHER_CODE_MAP.put(77, "冰粒/霰");
        WEATHER_CODE_MAP.put(80, "小阵雨");
        WEATHER_CODE_MAP.put(81, "中阵雨");
        WEATHER_CODE_MAP.put(82, "大阵雨");
        WEATHER_CODE_MAP.put(85, "小阵雪");
        WEATHER_CODE_MAP.put(86, "大阵雪");
        WEATHER_CODE_MAP.put(95, "雷阵雨");
        WEATHER_CODE_MAP.put(96, "雷阵雨伴有轻度冰雹");
        WEATHER_CODE_MAP.put(99, "雷阵雨伴有重度冰雹");
    }


    @Tool(name = "weather_query", description = "查询指定城市的当前实时天气信息，包括温度、体感温度、湿度、降水量、风速和天气状况描述")
    public String weatherQuery(String location){
        if(StrUtil.isEmpty(location)){
            return "请输入有效城市名称查询天气";
        }
        try{
            //UriComponentsBuilder 是 Spring 的 URL 拼装工，
            // Builder 帮你拼 URL：基础地址 + 逐个 query 参数；用 build().encode().toUri() 拿 URI 对象，避免 RestTemplate 对中文二次编码
        URI geocodeUri = UriComponentsBuilder.fromHttpUrl("https://geocoding-api.open-meteo.com/v1/search")
                .queryParam("name", location)
                .queryParam("count", 1)
                .queryParam("language", "zh")
                .build().encode().toUri();
        //这三行是发请求前的"包装"步骤：先做信封（请求头），再打包成请求（HttpEntity）。
        HttpHeaders httpHeaders = new org.springframework.http.HttpHeaders();
        //HTTP 请求除了 URL 和参数，还带一叠"附加信息"叫请求头（headers）：
            // Content-Type、User-Agent、Cookie 等都装在这里。
            // HttpHeaders 就是一个 Map 结构的容器，用来装这些键值对
        httpHeaders.set("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
        //User-Agent 告诉服务器"我是谁"——是浏览器、手机还是程序。这里把一长串 Chrome 的 UA 字符串填进去
            // ，目的就是伪装：默认情况下 Java 程序发请求，UA 是类似 Java/17.0.16 的样子，
            // 很多 API 服务器一看是程序就直接拒绝（反爬策略）。伪装成 Chrome 浏览器，服务器就以为你是正常用户来敲门。
        HttpEntity<Void> entity = new HttpEntity<>(httpHeaders);
        //HttpEntity = 请求头 + 请求体的组合包装，泛型 Void 表示"这个请求没有请求体"（GET 请求只需要带请求头，不用带数据）。
            // 打包好之后，这个 entity 才能作为整体传给 restTemplate.exchange(...)。

        ResponseEntity<String> geoCodeResponse = restTemplate.exchange(geocodeUri, HttpMethod.GET,entity,String.class);
//restTemplate.exchange(URL, HttpMethod.GET, HttpEntity, String.class) 四个入参：
// 去哪（地址）、用什么动作（GET）、带什么（请求打包件）、要什么格式回来（响应体转 String）。
// 返回 ResponseEntity 完整信封，getBody() 取纯文本
        JsonNode geoCodeNode = ObjectMapper.readTree((geoCodeResponse.getBody()));
            JsonNode results = geoCodeNode.path("results");
            if (!results.isArray() || results.isEmpty()) {
                return "没有找到该城市";
            }
        //readTree 把 JSON 转成树，按字段名 path 找到节点，asDouble/asText 转成 Java 类型。
        JsonNode cityInfo = geoCodeNode.path("results").get(0);
        double latitude = cityInfo.path("latitude").asDouble();
        double longitude = cityInfo.path("longitude").asDouble();
        String cityName = cityInfo.path("name").asText();
        String country = cityInfo.path("country").asText();
        String admin1 = cityInfo.path("admin1").asText();
        // 2. 调用 Forecast API 查询实时天气
            //拼url
        URI weatherUri = UriComponentsBuilder.fromHttpUrl("https://api.open-meteo.com/v1/forecast")
                .queryParam("latitude", latitude)
                .queryParam("longitude", longitude)
                .queryParam("current", "temperature_2m,relative_humidity_2m,apparent_temperature,precipitation,weather_code,wind_speed_10m")
                .queryParam("timezone", "auto")
                .build().encode().toUri();
        //调用外部的接口，请求网址，请求方式，请求头（刚刚构造过了)
        ResponseEntity<String> weatherResponse = restTemplate.exchange(weatherUri, HttpMethod.GET, entity, String.class);
        JsonNode weatherNode = ObjectMapper.readTree(weatherResponse.getBody());

        if (!weatherNode.has("current")) {
            return "获取城市 '" + location + "' 的天气数据失败，请稍后重试。";
        }
        JsonNode current = weatherNode.path("current");
        double temp = current.path("temperature_2m").asDouble();
        int humidity = current.path("relative_humidity_2m").asInt();
        double apparentTemp = current.path("apparent_temperature").asDouble();
        double precipitation = current.path("precipitation").asDouble();
        int weatherCode = current.path("weather_code").asInt();
        double windSpeed = current.path("wind_speed_10m").asDouble();
        String time = current.path("time").asText();

        String weatherDesc = WEATHER_CODE_MAP.getOrDefault(weatherCode, "未知天气");
        return String.format("城市: %s (%s, %s)\n" +
                        "当前天气: %s\n" +
                        "当前温度: %.1f°C (体感温度: %.1f°C)\n" +
                        "相对湿度: %d%%\n" +
                        "降水量: %.1f mm\n" +
                        "风速: %.1f km/h\n" +
                        "更新时间: %s",
                cityName, admin1, country, weatherDesc, temp, apparentTemp, humidity, precipitation, windSpeed, time);

    }catch (Exception e){
            log.error("查询天气信息时发生异常: {}", e.getMessage(), e);
            return "查询天气失败，发生系统异常: " + e.getMessage();
        }


    }

}

