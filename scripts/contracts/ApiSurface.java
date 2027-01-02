import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import javax.lang.model.element.Modifier;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

/** 只解析本工程源码。生成参考资料不需要供应商类库、运行中的 Spring 或真实凭据。 */
public final class ApiSurface extends TreePathScanner<Void, String> {
    private final Trees trees;
    private final CompilationUnitTree unit;
    private final String file;

    private ApiSurface(Trees trees, CompilationUnitTree unit) {
        this.trees = trees;
        this.unit = unit;
        file = Path.of("").toAbsolutePath().relativize(Path.of(unit.getSourceFile().toUri())).toString().replace('\\', '/');
    }

    private static void emit(String... fields) {
        System.out.println(java.util.Arrays.stream(fields).map(x -> x.replaceAll("\\s+", " ").strip())
                .collect(Collectors.joining("\t")));
    }

    private static String shortName(AnnotationTree item) {
        String name = item.getAnnotationType().toString();
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static ExpressionTree argument(AnnotationTree item, String key) {
        for (var arg : item.getArguments()) {
            if (arg instanceof AssignmentTree pair) {
                if (pair.getVariable().toString().equals(key)) return pair.getExpression();
            } else if ("value".equals(key)) return arg;
        }
        return null;
    }

    private static String string(ExpressionTree expr) {
        if (expr instanceof LiteralTree literal && literal.getValue() instanceof String value) return value;
        throw new IllegalStateException("需要明确的字符串常量，无法提取 " + expr);
    }

    private static String value(AnnotationTree item, String key, String fallback) {
        var arg = argument(item, key);
        return arg == null ? fallback : string(arg);
    }

    private static List<String> paths(AnnotationTree annotation) {
        var path = argument(annotation, "path");
        if (path == null) path = argument(annotation, "value");
        if (path == null) return List.of("");
        if (path instanceof NewArrayTree array)
            return array.getInitializers().stream().map(ApiSurface::string).toList();
        return List.of(string(path));
    }

    private String doc(MethodTree method) {
        String doc = trees.getDocComment(trees.getPath(unit, method));
        if (doc == null || doc.isBlank())
            throw new IllegalStateException("缺少接口说明 " + file + " " + method.getName());
        return doc;
    }

    private String line(Tree node) {
        return Long.toString(unit.getLineMap().getLineNumber(trees.getSourcePositions().getStartPosition(unit, node)));
    }

    private static String parameters(MethodTree method) {
        List<String> params = new ArrayList<>();
        for (var param : method.getParameters()) {
            for (var ann : param.getModifiers().getAnnotations()) {
                String from = switch (shortName(ann)) {
                    case "PathVariable" -> "路径";
                    case "RequestHeader" -> "头";
                    case "RequestParam" -> "查询";
                    case "RequestBody" -> "正文";
                    default -> throw new IllegalStateException("未识别的参数注解 " + ann);
                };
                String name = value(ann, "name", value(ann, "value", param.getName().toString()));
                String defaultValue = value(ann, "defaultValue", "");
                boolean optional = "false".equals(String.valueOf(argument(ann, "required"))) || !defaultValue.isBlank();
                String field = from.equals("正文") ? "" : name + " ";
                params.add(from + " " + field + param.getType() + (optional ? "（可选）" : "")
                        + (defaultValue.isBlank() ? "" : " 默认 " + defaultValue));
            }
        }
        return String.join(" · ", params);
    }

    private void endpoint(ClassTree type, MethodTree method, String verb, String path, String condition) {
        emit("route", verb, path, type.getSimpleName().toString(), method.getName().toString(),
                verb.equals("WS") ? "" : parameters(method),
                verb.equals("WS") ? "WebSocket" : method.getReturnType().toString(),
                condition, doc(method), file, line(method));
    }

    @Override public Void visitClass(ClassTree type, String outer) {
        String name = (outer.isEmpty() ? "" : outer + ".") + type.getSimpleName();
        String condition = "";
        List<String> bases = List.of("");
        for (var ann : type.getModifiers().getAnnotations()) {
            switch (shortName(ann)) {
                case "RequestMapping" -> bases = paths(ann);
                case "ConditionalOnProperty" -> condition = ann.toString();
                case "JsonSubTypes" -> {
                    if (name.equals("ControlEvent") && argument(ann, "value") instanceof NewArrayTree array) {
                        for (var elem : array.getInitializers()) {
                            var pair = (AnnotationTree) elem;
                            emit("event", value(pair, "name", ""), argument(pair, "value").toString().replace(".class", ""));
                        }
                    }
                }
            }
        }
        List<String> fields = new ArrayList<>();
        for (Tree member : type.getMembers()) {
            if (member instanceof VariableTree variable) {
                if (type.getKind() == Tree.Kind.RECORD && !variable.getModifiers().getFlags().contains(Modifier.STATIC)) {
                    String field = variable.getName().toString();
                    boolean required = false;
                    for (var ann : variable.getModifiers().getAnnotations()) {
                        if (!shortName(ann).equals("JsonProperty")) continue;
                        field = value(ann, "value", field);
                        required = "true".equals(String.valueOf(argument(ann, "required")));
                    }
                    fields.add(field + " " + variable.getType() + (required ? "（必填）" : ""));
                }
                if (name.equals("PlaybookController") && variable.getName().contentEquals("OPERATIONS")
                        && variable.getInitializer() instanceof MethodInvocationTree list) {
                    for (var operation : list.getArguments()) emit("operation", string(operation));
                }
            }
            if (!(member instanceof MethodTree method)) continue;
            for (var ann : method.getModifiers().getAnnotations()) {
                String label = shortName(ann);
                if (label.equals("JsonProperty") && type.getKind() == Tree.Kind.RECORD)
                    fields.add(value(ann, "value", method.getName().toString()) + " " + method.getReturnType());
                if (!label.endsWith("Mapping")) continue;
                if (!Set.of("GetMapping","PostMapping","PutMapping","DeleteMapping","PatchMapping").contains(label))
                    throw new IllegalStateException("未识别的入口 " + ann);
                String verb = label.replace("Mapping", "").toUpperCase(Locale.ROOT);
                for (var base : bases) for (var path : paths(ann)) endpoint(type, method, verb, base + path, condition);
            }
            final String enabled = condition;
            if (method.getName().contentEquals("registerWebSocketHandlers")) {
                new TreeScanner<Void, Void>() {
                    @Override public Void visitMethodInvocation(MethodInvocationTree call, Void ignored) {
                        if (call.getMethodSelect().toString().endsWith(".addHandler")) {
                            var args = call.getArguments();
                            for (int i = 1; i < args.size(); i++)
                                endpoint(type, method, "WS", string(args.get(i)), enabled);
                        }
                        return super.visitMethodInvocation(call, ignored);
                    }
                }.scan(method.getBody(), null);
            }
            if (name.equals("CallDesk.Command") && method.getName().contentEquals("decode")) {
                new TreeScanner<Void, Void>() {
                    @Override public Void visitSwitchExpression(SwitchExpressionTree node, Void ignored) {
                        if (node.getExpression().toString().contains("required(action)")) {
                            for (var item : node.getCases()) for (var key : item.getExpressions()) emit("action", string(key));
                        }
                        return super.visitSwitchExpression(node, ignored);
                    }
                }.scan(method.getBody(), null);
            }
        }
        if (type.getKind() == Tree.Kind.RECORD)
            emit("record", name, String.join(" · ", fields), file, line(type));
        return super.visitClass(type, name);
    }

    public static void main(String[] args) throws IOException {
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8);
             var paths = Files.walk(Path.of("src/main/java"))) {
            var sources = paths.filter(f -> f.toString().endsWith(".java")).sorted().toList();
            var task = (JavacTask) compiler.getTask(null, files, diagnostics, List.of("-proc:none", "--release", "21"),
                    null, files.getJavaFileObjectsFromPaths(sources));
            var trees = Trees.instance(task);
            for (var unit : task.parse()) new ApiSurface(trees, unit).scan(unit, "");
            for (var event : diagnostics.getDiagnostics())
                if (event.getKind() == Diagnostic.Kind.ERROR) throw new IllegalStateException(event.toString());
        }
    }
}
