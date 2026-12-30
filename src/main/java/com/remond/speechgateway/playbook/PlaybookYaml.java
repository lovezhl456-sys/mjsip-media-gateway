package com.remond.speechgateway.playbook;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

/** 只读结构节点，禁止构造任意对象和合并字段。on、数字键和前导零都按原文处理。 */
public final class PlaybookYaml {
    private static final int LIMIT = 48 * 1024;
    private static final Set<Tag> SCALAR = Set.of(Tag.STR, Tag.INT, Tag.BOOL);

    private PlaybookYaml() {}

    public static Map<String, Object> read(String source) {
        if (source == null || source.isBlank() || source.length() > LIMIT)
            throw new IllegalArgumentException("请提供非空的剧本，最多 49152 个字符");
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setNestingDepthLimit(10);
        options.setCodePointLimit(LIMIT);
        try {
            Node root = new Yaml(options).compose(new StringReader(source));
            if (!(root instanceof MappingNode map)) throw new IllegalArgumentException("剧本根节点须为键值表");
            return mapping(map);
        } catch (MarkedYAMLException error) {
            var mark = error.getProblemMark();
            String line = mark == null ? "" : "第 " + (mark.getLine() + 1) + " 行";
            throw new IllegalArgumentException(line + " YAML 无效，请检查缩进、引号与引用");
        } catch (YAMLException error) {
            throw new IllegalArgumentException("YAML 无效，禁止别名、过深嵌套和自定义类型");
        }
    }

    private static String scalar(Node node) {
        if (node instanceof ScalarNode s && s.getAnchor() == null && SCALAR.contains(s.getTag()))
            return s.getValue();
        throw invalid(node);
    }

    private static Map<String, Object> mapping(MappingNode map) {
        if (map.getAnchor() != null || !map.getTag().equals(Tag.MAP)) throw invalid(map);
        var result = new LinkedHashMap<String, Object>();
        for (var entry : map.getValue()) {
            String name = scalar(entry.getKeyNode());
            if (!name.matches("[a-z][a-z0-9_]{0,47}") || Set.of("constructor", "prototype").contains(name))
                throw invalid(entry.getKeyNode());
            if (result.containsKey(name)) throw new IllegalArgumentException("重复字段或场景 " + name);
            Node child = entry.getValueNode();
            if (child instanceof MappingNode sub) {
                result.put(name, mapping(sub));
            } else if (child instanceof SequenceNode list) {
                if (list.getAnchor() != null || !list.getTag().equals(Tag.SEQ)) throw invalid(child);
                result.put(name, list.getValue().stream().map(PlaybookYaml::scalar).toList());
            } else {
                result.put(name, scalar(child));
            }
        }
        return result;
    }

    private static IllegalArgumentException invalid(Node node) {
        return new IllegalArgumentException("第 " + (node.getStartMark().getLine() + 1)
                + " 行需要普通文本、数字或小写标识符，不支持锚点、空值和特殊类型");
    }

    /** 表单只提交 JSON 的基本类型，保留有序键值表，重新进入同一份编译校验。 */
    public static String write(Map<String, ?> data) {
        var options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setSplitLines(false);
        options.setIndent(2);
        String text = new Yaml(options).dump(plain(data, 0));
        if (text.length() > LIMIT) throw new IllegalArgumentException("剧本超出长度限制");
        return text;
    }

    private static Object plain(Object item, int depth) {
        if (depth > 8) throw new IllegalArgumentException("剧本嵌套过深");
        if (item instanceof Map<?, ?> m) {
            var result = new LinkedHashMap<String, Object>();
            m.forEach((k, v) -> result.put(String.valueOf(k), plain(v, depth + 1)));
            return result;
        }
        if (item instanceof List<?> list) {
            var result = new ArrayList<>();
            for (var value : list) result.add(plain(value, depth + 1));
            return result;
        }
        if (item instanceof Integer || item instanceof String) return item;
        throw new IllegalArgumentException("剧本字段仅接受文本与整数");
    }
}
