import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.llm.turn.LocalTenModel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 用正式本机适配器复测已授权文本。每行只输出匿名题号、类别、结果和耗时。 */
public final class TenReview {
    private static final Set<String> TARGETS=Set.of("finished","unfinished","wait","backchannel");

    public static void main(String[] args) throws Exception {
        if (args.length!=2) throw new IllegalArgumentException("需要输入和新建结果 JSONL");
        var json=new ObjectMapper();
        int port=Integer.parseInt(System.getenv().getOrDefault("MJSIP_ATD_TEN_PORT","19384"));
        var dir=Path.of(System.getenv("MJSIP_ATD_TEN_DIR"));
        var key=Files.readString(dir.resolve("ten.key")).strip();
        try (var ten=new LocalTenModel(json,port,key);
             var reader=Files.newBufferedReader(Path.of(args[0]));
             var out=Files.newBufferedWriter(Path.of(args[1]),StandardOpenOption.CREATE_NEW)) {
            int n=0;
            String row;
            while ((row=reader.readLine())!=null) {
                var item=json.readTree(row);
                String id=item.path("id").asText(), expected=item.path("expected").asText();
                if (!id.matches("[A-Za-z0-9_.-]{1,64}") || !TARGETS.contains(expected)
                        || !item.path("text").isTextual()) throw new IllegalArgumentException("样本格式无效");
                String text=item.path("text").textValue();
                StringBuilder result=new StringBuilder();
                long at=System.nanoTime();
                try {
                    var call=ten.prepare(List.of(Map.of("role","user","content",text)));
                    call.execute(result::append);
                } catch (IOException failure) { result.append("unknown"); }
                long elapsed=(System.nanoTime()-at)/1000;
                out.write(json.writeValueAsString(Map.of("id",id,"expected",expected,
                        "predicted",result.toString(),"us",elapsed)));
                out.newLine();
                if (++n%25==0) out.flush();
            }
            System.out.println("已记录条数 "+n);
        }
    }
}
