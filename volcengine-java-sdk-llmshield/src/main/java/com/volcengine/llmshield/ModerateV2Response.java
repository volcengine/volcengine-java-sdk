package com.volcengine.llmshield;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.util.Iterator;
import java.util.Map;

// 审核响应结构
public class ModerateV2Response {
    // 定义全局复用的静态ObjectMapper
    private static final ObjectMapper GLOBAL_MAPPER = new ObjectMapper();

    // 静态代码块中初始化配置（仅执行一次）
    static {
        GLOBAL_MAPPER.enable(SerializationFeature.INDENT_OUTPUT);
        // 可在此处添加其他全局配置
        // GLOBAL_MAPPER.disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);
    }

    @JsonProperty("ResponseMetadata")
    private ResponseMetadata responseMetadata;

    @JsonProperty("Result")
    private ModerateV2Result result;

    // Getters and Setters
    public ResponseMetadata getResponseMetadata() {
        return responseMetadata;
    }

    public void setResponseMetadata(ResponseMetadata responseMetadata) {
        this.responseMetadata = responseMetadata;
    }

    public ModerateV2Result getResult() {
        return result;
    }

    public void setResult(ModerateV2Result result) {
        this.result = result;
    }

    // 重写toString方法，返回JSON格式
    @Override
    public String toString() {
        try {
            Object sanitized = sanitizeLogBody(this);
            return GLOBAL_MAPPER.writeValueAsString(sanitized);
        } catch (Exception e) {
            return super.toString();
        }
    }

    private static Object sanitizeLogBody(Object value) {
        try {
            byte[] raw = GLOBAL_MAPPER.writeValueAsBytes(value);
            Object sanitized = GLOBAL_MAPPER.readValue(raw, Object.class);
            removeMultiPartFields(sanitized);
            return sanitized;
        } catch (Exception e) {
            return value;
        }
    }

    @SuppressWarnings("unchecked")
    private static void removeMultiPartFields(Object value) {
        if (value instanceof Map) {
            Map<Object, Object> map = (Map<Object, Object>) value;
            Iterator<Map.Entry<Object, Object>> iterator = map.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<Object, Object> entry = iterator.next();
                if ("MultiPart".equals(entry.getKey())) {
                    iterator.remove();
                    continue;
                }
                removeMultiPartFields(entry.getValue());
            }
            return;
        }
        if (value instanceof Iterable) {
            for (Object child : (Iterable<?>) value) {
                removeMultiPartFields(child);
            }
        }
    }
}
