package com.remond.speechgateway.web;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.remond.speechgateway.web.SessionController.InterruptRequest;
import java.io.IOException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import java.util.List;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 只约束会改变通话的 JSON。其余 Spring DTO、诊断存档与合作方消息继续沿用原来的绑定。 */
@Configuration(proxyBeanMethods = false)
class SessionJson implements WebMvcConfigurer {
    private final ObjectMapper input;

    SessionJson(ObjectMapper application) {
        var fields = strict(application);
        // 空正文允许自动打断。JSON null 与显式 generation:null 不能冒充省略字段。
        var module = new SimpleModule().addDeserializer(InterruptRequest.class, new JsonDeserializer<InterruptRequest>() {
            @Override public InterruptRequest getNullValue(DeserializationContext context) throws JsonMappingException {
                return context.reportInputMismatch(InterruptRequest.class, "需要打断参数对象");
            }

            @Override public InterruptRequest deserialize(JsonParser parser, DeserializationContext context) throws IOException {
                JsonNode body = parser.readValueAsTree();
                if (!body.isObject() || body.path("generation").isNull()) return getNullValue(context);
                return fields.treeToValue(body, InterruptRequest.class);
            }
        });
        input = fields.copy().registerModule(module);
    }

    static ObjectMapper strict(ObjectMapper application) {
        var json = application.copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        for (var type : List.of(LogicalType.Integer, LogicalType.Boolean)) {
            json.coercionConfigFor(type)
                    .setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.String, CoercionAction.Fail);
        }
        json.coercionConfigFor(LogicalType.Boolean).setCoercion(CoercionInputShape.Integer, CoercionAction.Fail);
        json.coercionConfigFor(LogicalType.Textual)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        return json;
    }

    @Override public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
        for (var converter : converters) {
            if (!(converter instanceof MappingJackson2HttpMessageConverter jackson)) continue;
            for (var type : List.of(SessionController.CreateSessionRequest.class, SessionController.InterruptRequest.class)) {
                jackson.registerObjectMappersForType(type, mappings ->
                        jackson.getSupportedMediaTypes().forEach(media -> mappings.put(media, input)));
            }
        }
    }
}
