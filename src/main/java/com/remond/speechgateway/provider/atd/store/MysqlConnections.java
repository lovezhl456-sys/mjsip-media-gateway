package com.remond.speechgateway.provider.atd.store;

import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Set;

import static com.remond.speechgateway.provider.atd.store.StoreException.Reason.CONFIGURATION;

/** 配置限定为单个 JDBC 目标。用户和口令独立传入，禁止在 URL 中拼接额外的驱动选项。 */
final class MysqlConnections implements MysqlVoiceStore.Connections {
    private final String url;
    private final String user;
    private final String password;

    static MysqlConnections fromEnvironment() {
        return new MysqlConnections(System.getenv("MJSIP_ATD_DB_URL"), System.getenv("MJSIP_ATD_DB_USER"),
                System.getenv("MJSIP_ATD_DB_PASSWORD"));
    }

    MysqlConnections(String url, String user, String password) {
        if (user == null || user.isBlank() || password == null || password.isEmpty())
            throw new StoreException(CONFIGURATION);
        this.url = connectionUrl(url);
        this.user = user;
        this.password = password;
    }

    static String connectionUrl(String url) {
        if (url == null || !url.startsWith("jdbc:mysql://")) throw new StoreException(CONFIGURATION);
        URI uri;
        try {
            uri = URI.create(url.substring("jdbc:".length()));
        } catch (IllegalArgumentException e) {
            throw new StoreException(CONFIGURATION);
        }
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535
                || !uri.getRawPath().matches("/[A-Za-z0-9_]{1,64}"))
            throw new StoreException(CONFIGURATION);
        boolean local = Set.of("127.0.0.1", "localhost", "[::1]").contains(uri.getHost());
        return url + "?connectTimeout=2000&socketTimeout=4000&allowLoadLocalInfile=false"
                + "&sslMode=" + (local ? "PREFERRED" : "VERIFY_IDENTITY");
    }

    @Override public Connection open() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }
}
