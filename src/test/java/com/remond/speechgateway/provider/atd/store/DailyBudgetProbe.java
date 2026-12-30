package com.remond.speechgateway.provider.atd.store;

import java.sql.SQLException;
import java.util.List;

/** 仅手动运行在预置合成数据的本机 MySQL。只读接通资格，不发送模型请求。 */
public final class DailyBudgetProbe {
    private DailyBudgetProbe() {}

    public static void main(String[] args) {
        String url=System.getenv("MJSIP_ATD_DB_URL");
        if (args.length!=2 || !"--isolated".equals(args[0]) || !List.of("open","blocked").contains(args[1])
                || url==null || !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/voice_gateway")
                || !"daily-gpt".equals(System.getenv("MJSIP_ATD_GATEWAY_MODE")))
            throw new IllegalArgumentException("需要隔离的回环库及预计状态 open 或 blocked");
        var db=MysqlConnections.fromEnvironment();
        for (String zone:List.of("SYSTEM","+00:00","+08:00","-05:00","+05:30")) {
            var store=new MysqlVoiceStore(()->{
                var connection=db.open();
                try (var statement=connection.prepareStatement("SET SESSION time_zone = ?")) {
                    statement.setString(1,zone);
                    statement.execute();
                    return connection;
                } catch (SQLException error) {
                    connection.close();
                    throw error;
                }
            },GptTariff.DAILY);
            boolean approved;
            try {
                if (!store.load().dailyGpt()) throw new AssertionError("未启用日额度");
                approved=true;
            } catch (StoreException error) {
                if (error.reason()!=StoreException.Reason.BUDGET) throw error;
                approved=false;
            }
            if (approved!="open".equals(args[1])) throw new AssertionError("日界判定不一致 "+zone);
            System.out.println(zone+" "+args[1]);
        }
    }
}
