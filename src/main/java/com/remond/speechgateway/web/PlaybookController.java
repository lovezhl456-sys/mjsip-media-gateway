package com.remond.speechgateway.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.playbook.Playbook;
import com.remond.speechgateway.playbook.PlaybookYaml;
import com.remond.speechgateway.playbook.Rehearsal;
import com.remond.speechgateway.playbook.runtime.PlaybookService;
import com.remond.speechgateway.playbook.store.PlaybookCatalog;
import com.remond.speechgateway.provider.atd.PlaybookBooking;
import com.remond.speechgateway.support.ConsoleAccess;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 只允许本机工作台操作草稿、演练及已开放的分机，不暴露通用呼叫控制或文件操作。 */
@RestController
@RequestMapping("/v1/playbooks")
public final class PlaybookController {
    private static final int LIMIT = 256 * 1024;
    private static final Set<String> OPERATIONS = Set.of("validate", "simulate", "draft", "publish", "restore",
            "disable", "version", "report", "retry");
    private final String ticket = UUID.randomUUID().toString();
    private final Semaphore slots = new Semaphore(3);
    private final PlaybookService service;
    private final ObjectMapper json;

    private final int port;

    public PlaybookController(PlaybookService service, ObjectMapper json,
            @org.springframework.beans.factory.annotation.Value("${gateway.voice-test.console-port:8080}") int port) {
        if (port < 1 || port > 65535) throw new IllegalArgumentException("工作台端口无效");
        this.port = port;
        this.service = service;
        this.json = json;
    }

    private static ResponseEntity<Object> reply(int status, Object result) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff").body(result);
    }

    private static ResponseEntity<Object> error(int status, String error) { return reply(status, Map.of("error", error)); }

    /** 读取分机、草稿、已发布版本和操作票。未启用返回 404，存储不可用返回 503。 */
    @GetMapping("/workspace")
    public ResponseEntity<Object> workspace(HttpServletRequest request) {
        if (!service.configured() || !ConsoleAccess.local(request, port)) return error(404, "剧本服务未启用");
        if (!service.enabled()) return error(503, "剧本存储不可用，请核对配置与目录。原有电话仍可使用。");
        return reply(200, workspace());
    }

    private Map<String, Object> workspace() {
        var catalog = service.catalog();
        var state = catalog.state();
        var view = new LinkedHashMap<String, Object>();
        view.put("ticket", ticket);
        view.put("revision", state.revision());
        view.put("numbers", catalog.numbers().stream().sorted().toList());
        view.put("bindings", state.bindings());
        view.put("drafts", state.drafts().values().stream()
                .sorted(Comparator.comparing(PlaybookCatalog.Draft::updated).reversed()).toList());
        view.put("releases", state.releases().values().stream()
                .sorted(Comparator.comparing(PlaybookCatalog.Release::at).reversed())
                .map(r -> Map.of("id", r.id(), "name", r.name(), "version", r.version(),
                        "at", r.at(), "digest", r.digest())).toList());
        view.put("changes", state.changes().reversed().stream().limit(100).toList());
        view.put("runs", service.runs().latest());
        view.put("archiveErrors", service.archiveErrors());
        view.put("seats", service.hasSeat());
        view.put("demo", service.demo());
        return view;
    }

    /** 用本机同源 JSON 和 X-Voice-Playbook 操作票提交指定剧本动作。正文上限 256 KiB。版本冲突返回 409，参数不合法返回 422。 */
    @PostMapping("/{operation}")
    public ResponseEntity<Object> execute(HttpServletRequest request, @PathVariable String operation) {
        if (!service.enabled() || !OPERATIONS.contains(operation)) return error(404, "操作未启用");
        if (!ConsoleAccess.local(request, port) || request.getHeader("Origin") == null ||
                !ticket.equals(request.getHeader("X-Voice-Playbook"))) return error(403, "请从本机语音中控重新打开剧本");
        if (request.getContentType() == null || !request.getContentType().split(";", 2)[0].equalsIgnoreCase("application/json"))
            return error(415, "仅接受 JSON");
        if (request.getContentLengthLong() > LIMIT) return error(413, "请求过大");
        if (!slots.tryAcquire()) return error(429, "操作过于频繁，请稍后重试");
        try {
            byte[] bytes = request.getInputStream().readNBytes(LIMIT + 1);
            if (bytes.length > LIMIT) return error(413, "请求过大");
            JsonNode data = json.readTree(bytes);
            if (data == null || !data.isObject()) return error(400, "请求体无效");
            return apply(operation, data);
        } catch (PlaybookCatalog.Conflict conflict) {
            return error(409, conflict.getMessage());
        } catch (IllegalArgumentException invalid) {
            return error(422, "剧本或当前操作参数无效");
        } catch (JsonProcessingException invalid) {
            return error(400, "无法解析请求内容");
        } catch (IOException failure) {
            return error(503, "本机剧本存储暂时不可用，请重新读取");
        } finally {
            slots.release();
        }
    }

    private ResponseEntity<Object> apply(String operation, JsonNode data) throws IOException {
        var catalog = service.catalog();
        String id = data.path("id").asText("");
        String number = data.path("number").asText("");
        int version = data.path("version").asInt(-1);
        long revision = data.path("revision").asLong(-1);
        Map<String, Object> form = null;
        try {
            switch (operation) {
                case "validate", "simulate", "draft" -> {
                    String source = data.path("source").asText("");
                    if (data.has("form")) {
                        if (!data.path("form").isObject() || data.has("source")) return error(400, "表单格式无效");
                        source = PlaybookYaml.write(json.convertValue(data.path("form"), new TypeReference<>() {}));
                    }
                    form = PlaybookYaml.read(source);
                    Playbook book = Playbook.compile(source);
                    if (operation.equals("validate")) return reply(200, Map.of("source", source, "form", form,
                            "scenes", book.size(), "id", book.id(), "name", book.name()));
                    if (operation.equals("simulate")) {
                        if (!data.path("steps").isArray()) return error(400, "演练步骤无效");
                        var steps = json.convertValue(data.get("steps"), new TypeReference<List<Rehearsal.Step>>() {});
                        return reply(200, new Rehearsal(book, new PlaybookBooking()).replay(steps));
                    }
                    catalog.saveDraft(revision, source);
                }
                case "publish" -> catalog.publish(revision, number, id);
                case "restore" -> catalog.restore(revision, number, id, version);
                case "disable" -> catalog.disable(revision, number);
                case "version" -> {
                    var entry = catalog.state().releases().get(id + "@" + version);
                    if (entry == null) return error(404, "版本不存在");
                    return reply(200, entry);
                }
                case "report" -> { return reply(200, service.runs().detail(id)); }
                case "retry" -> {
                    if (service.demo()) return error(409, "本机演练不调用结束服务");
                    service.runs().retry(id);
                }
                default -> throw new IllegalArgumentException("操作未登记");
            }
            return reply(200, workspace());
        } catch (IllegalArgumentException invalid) {
            String problem = invalid.getMessage();
            if (problem == null || problem.length() > 220 || invalid.getCause() != null || problem.startsWith("Invalid UUID"))
                problem = "请检查当前操作参数";
            return reply(422, form == null ? Map.of("error", problem) : Map.of("error", problem, "form", form));
        }
    }
}
