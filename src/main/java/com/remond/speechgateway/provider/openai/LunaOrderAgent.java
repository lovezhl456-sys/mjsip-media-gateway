package com.remond.speechgateway.provider.openai;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

final class LunaOrderAgent {
    private static final URI RESPONSES = URI.create("https://api.openai.com/v1/responses");
    private static final String INSTRUCTIONS = """
            你是虚构订单 QX7042 的后台客服，输出直接给阿里 TTS 朗读的普通话纯文本。
            初始配送时间为周五下午三点半，送到三号楼。只处理当前来电，任何修改都仅在本通模拟会话生效。
            订单内有两台白色空气净化器、三盒替换滤芯、一套墙面安装支架、两根三米长的延长线、
            四盒无香清洁布、五个电缆收纳夹和六块备用密封垫。
            收到清单请求时逐项朗读数量、名称和已有规格，句末用句号，直接从第一项开始。
            用户要求完整详细地读清单时，写七个句子，每件商品一句，每句约二十五个汉字。
            用自然的清点口语说明数量和已知规格；可用“这一项登记的是”“请留意核对数量”等衔接，勿添加未知规格。
            对于核对、改约和备注，直接确认当前结果；优先采用用户最新明确说出的时间、地址和备注，
            保留已确认但本次未修改的字段。改约时回答最新的时间和地址；追加备注时复述备注原话。
            最新一条用户消息是本次任务，前面的消息和助手文本是会话上下文。
            不使用 Markdown、标题、问候和追问套话，不替用户补全未提供的地址或时间。
            """;
    private final HttpClient http;
    private final ObjectMapper json;
    private final URI endpoint;
    private final String apiKey;

    LunaOrderAgent(LiveSettings live, URI apiBase, HttpClient http, ObjectMapper json) {
        this.http = http;
        this.json = json;
        this.apiKey = live.officialEndpoint() ? live.apiKey() : null;
        if (live.officialEndpoint()) {
            endpoint = RESPONSES;
        } else {
            if (apiBase == null || !"http".equals(apiBase.getScheme()) || !"127.0.0.1".equals(apiBase.getHost())
                    || apiBase.getRawUserInfo() != null || apiBase.getRawQuery() != null
                    || apiBase.getRawFragment() != null || !"/v1".equals(apiBase.getRawPath())) {
                throw new IllegalArgumentException("A local Live fixture requires local SPEECH_API_BASE");
            }
            endpoint = URI.create(apiBase + "/responses");
        }
    }

    record Message(String role, String content) {}

    String reply(List<Message> context) throws Exception {
        var requestBody = json.createObjectNode().put("model", "gpt-6-luna")
                .put("instructions", INSTRUCTIONS).put("store", false).put("max_output_tokens", 420);
        requestBody.putObject("reasoning").put("effort", "none");
        var input = requestBody.putArray("input");
        for (Message message : context) {
            input.addObject().put("role", message.role()).put("content", message.content());
        }
        var request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json");
        if (apiKey != null) {
            request.header("Authorization", "Bearer " + apiKey);
        }
        var pending = http.sendAsync(request.POST(HttpRequest.BodyPublishers.ofString(requestBody.toString())).build(),
                HttpResponse.BodyHandlers.ofString());
        try {
            var response = pending.get(16, TimeUnit.SECONDS);
            if (response.statusCode() / 100 != 2) {
                throw new IOException("Luna Responses HTTP " + response.statusCode());
            }
            var result = json.readTree(response.body());
            var text = new StringBuilder();
            for (var item : result.path("output")) {
                if ("message".equals(item.path("type").asText())) {
                    for (var part : item.path("content")) {
                        if ("output_text".equals(part.path("type").asText())) {
                            text.append(part.path("text").asText());
                        }
                    }
                }
            }
            if (!"completed".equals(result.path("status").asText()) || text.toString().isBlank()) {
                throw new IOException("Luna response contained no complete reply");
            }
            return text.toString().strip();
        } finally {
            pending.cancel(true);
        }
    }
}
