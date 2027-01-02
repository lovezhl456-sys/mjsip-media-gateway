package com.remond.speechgateway.playbook.store;

import com.remond.speechgateway.support.JsonFiles;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.playbook.Playbook;
import com.remond.speechgateway.playbook.PlaybookSamples;
import com.remond.speechgateway.playbook.PlaybookYaml;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 只有管理线程写目录。先编译、再持久化、最后一次性切换引用，呼叫建立只读内存。 */
public final class PlaybookCatalog implements AutoCloseable {
    public record Draft(String id, String name, long updated, String source) {}
    public record Release(String id, String name, int version, long at, String digest, String source) {}
    public record Change(long revision, long at, String operation, String number, String from, String to) {}
    public record State(long revision, Map<String, Draft> drafts, Map<String, Release> releases,
                        Map<String, String> bindings, List<Change> changes) {
        public State {
            drafts = Map.copyOf(drafts);
            releases = Map.copyOf(releases);
            bindings = Map.copyOf(bindings);
            changes = List.copyOf(changes);
        }
    }
    public static final class Conflict extends IllegalStateException {
        public Conflict() { super("剧本或号码配置已更新，请刷新后核对本次改动"); }
    }

    private record Snapshot(State state, Map<String, Playbook> live) {}
    private final Set<String> numbers;
    private final JsonFiles files;
    private final Path file;
    private final FileChannel owner;
    private final FileLock lock;
    private volatile Snapshot active;

    public PlaybookCatalog(Path directory, Set<String> numbers, ObjectMapper mapper,
                           String seedNumber, String seedSource) throws IOException {
        if (numbers.isEmpty() || numbers.stream().anyMatch(n -> !n.matches("[0-9]{1,20}")))
            throw new IllegalArgumentException("需要指定可使用剧本的分机");
        this.numbers = Set.copyOf(numbers);
        this.files = new JsonFiles(mapper);
        this.file = JsonFiles.directory(directory).resolve("catalog.json");
        owner = FileChannel.open(directory.resolve(".owner"), StandardOpenOption.WRITE, StandardOpenOption.CREATE,
                LinkOption.NOFOLLOW_LINKS);
        try {
            lock = owner.tryLock();
            if (lock == null) throw new IOException("剧本目录正在使用");
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                State state = files.read(file, State.class);
                validate(state);
                active = snapshot(state);
            } else init(seedNumber, seedSource);
        } catch (IOException | RuntimeException error) {
            owner.close();
            throw error;
        }
    }

    private void init(String number, String seed) throws IOException {
        var drafts = new LinkedHashMap<String, Draft>();
        for (var sample : PlaybookSamples.sources()) {
            var draft = draft(sample);
            drafts.put(draft.id(), draft);
        }
        var releases = new LinkedHashMap<String, Release>();
        var bindings = new LinkedHashMap<String, String>();
        var changes = new ArrayList<Change>();
        if (!number.isBlank()) {
            requireNumber(number);
            var draft = draft(seed == null || seed.isBlank() ? drafts.get("service").source() : seed);
            drafts.put(draft.id(), draft);
            var release = release(draft, 1);
            String key = key(release.id(), 1);
            releases.put(key, release);
            bindings.put(number, key);
            changes.add(new Change(1, System.currentTimeMillis(), "initialize", number, "", key));
        }
        save(new State(1, drafts, releases, bindings, changes));
    }

    private void validate(State state) throws IOException {
        if (state.revision() < 1) throw new IOException("剧本修订号无效");
        for (var e : state.drafts().entrySet()) {
            Draft draft = e.getValue();
            if (!e.getKey().equals(draft.id()) || !draft.id().equals(Playbook.compile(draft.source()).id()))
                throw new IOException("草稿标识不一致");
        }
        for (var e : state.releases().entrySet()) {
            Release r = e.getValue();
            var book = Playbook.compile(r.source());
            if (!e.getKey().equals(key(r.id(), r.version())) || !r.digest().equals(digest(r.source())) ||
                    !book.id().equals(r.id()) || book.version() != r.version()) throw new IOException("剧本版本不一致");
        }
    }

    private Snapshot snapshot(State state) {
        var live = new LinkedHashMap<String, Playbook>();
        state.bindings().forEach((number, key) -> {
            requireNumber(number);
            var release = state.releases().get(key);
            if (release == null) throw new IllegalArgumentException("号码引用的剧本不存在");
            live.put(number, Playbook.compile(release.source()));
        });
        return new Snapshot(state, Map.copyOf(live));
    }

    private void save(State state) throws IOException {
        var next = snapshot(state);
        files.write(file, state);
        active = next;
    }

    public State state() { return active.state(); }
    public Set<String> numbers() { return numbers; }
    public Playbook select(String number) { return active.live().get(number); }

    private void requireNumber(String number) {
        if (number == null || !numbers.contains(number)) throw new IllegalArgumentException("该分机未开放剧本管理");
    }

    private void check(long expected) {
        if (!lock.isValid()) throw new IllegalStateException("剧本目录已关闭");
        if (state().revision() != expected) throw new Conflict();
    }

    public synchronized State saveDraft(long expected, String source) throws IOException {
        check(expected);
        Draft draft = draft(source);
        var before = state();
        var drafts = new LinkedHashMap<>(before.drafts());
        drafts.put(draft.id(), draft);
        if (drafts.size() > 32) throw new IllegalArgumentException("最多管理 32 份剧本");
        save(new State(before.revision() + 1, drafts, before.releases(), before.bindings(), before.changes()));
        return state();
    }

    public synchronized State publish(long expected, String number, String id) throws IOException {
        check(expected);
        requireNumber(number);
        var before = state();
        Draft draft = before.drafts().get(id);
        if (draft == null) throw new IllegalArgumentException("请先保存被校验的草稿");
        int next = before.releases().values().stream().filter(r -> r.id().equals(id))
                .mapToInt(Release::version).max().orElse(0) + 1;
        Release version = release(draft, next);
        var releases = new LinkedHashMap<>(before.releases());
        String key = key(id, next);
        releases.put(key, version);
        return bind(before, releases, number, key, "publish");
    }

    public synchronized State restore(long expected, String number, String id, int version) throws IOException {
        check(expected);
        requireNumber(number);
        String key = key(id, version);
        if (!state().releases().containsKey(key)) throw new IllegalArgumentException("没有该历史版本");
        return bind(state(), state().releases(), number, key, "restore");
    }

    public synchronized State disable(long expected, String number) throws IOException {
        check(expected);
        requireNumber(number);
        return bind(state(), state().releases(), number, "", "disable");
    }

    private State bind(State before, Map<String, Release> releases, String number, String key, String operation)
            throws IOException {
        var bindings = new LinkedHashMap<>(before.bindings());
        String current = bindings.getOrDefault(number, "");
        if (current.equals(key)) throw new IllegalArgumentException("该分机已处于所选状态");
        if (key.isEmpty()) bindings.remove(number);
        else bindings.put(number, key);
        var changes = new ArrayList<>(before.changes());
        changes.add(new Change(before.revision() + 1, System.currentTimeMillis(), operation, number, current, key));
        save(new State(before.revision() + 1, before.drafts(), releases, bindings, changes));
        return state();
    }

    private static String key(String id, int version) { return id + "@" + version; }

    private static Draft draft(String source) {
        var book = Playbook.compile(source);
        return new Draft(book.id(), book.name(), System.currentTimeMillis(), source);
    }

    private static Release release(Draft draft, int version) {
        var tree = PlaybookYaml.read(draft.source());
        tree.put("version", version);
        String source = PlaybookYaml.write(tree);
        Playbook.compile(source);
        return new Release(draft.id(), draft.name(), version, System.currentTimeMillis(), digest(source), source);
    }

    private static String digest(String source) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source.getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override public synchronized void close() throws IOException { owner.close(); }
}
