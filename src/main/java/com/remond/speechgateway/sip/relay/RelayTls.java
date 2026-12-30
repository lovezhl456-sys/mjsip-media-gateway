package com.remond.speechgateway.sip.relay;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/** 专用节点双向认证。每个进程只读取自己的身份和允许对端的公钥证书。 */
final class RelayTls {
    private final SSLContext context;
    private final String host;
    private final InetSocketAddress address;
    private final List<X509Certificate> peers;

    RelayTls(Path dir, boolean server) throws IOException, GeneralSecurityException {
        var options=new Properties();
        try (var input=Files.newInputStream(dir.resolve("endpoint.properties"))) { options.load(input); }
        host=options.getProperty("host","");
        int port=Integer.parseInt(options.getProperty("port","0"));
        address=destination(host,port);
        var own=KeyStore.getInstance("PKCS12");
        var keys=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        var password=Files.readString(dir.resolve("identity.pass")).strip().toCharArray();
        try (var input=Files.newInputStream(dir.resolve("identity.p12"))) {
            own.load(input,password);
            keys.init(own,password);
        } finally { Arrays.fill(password,'\0'); }
        var trust=KeyStore.getInstance("PKCS12");
        trust.load(null,null);
        peers=server ? List.of(leaf(dir,"a"),leaf(dir,"b")) : List.of(leaf(dir,"hub"));
        if (server && peers.get(0).equals(peers.get(1))) throw new GeneralSecurityException("Distinct access identities required");
        for (int i=0;i<peers.size();i++) trust.setCertificateEntry("member"+i,peers.get(i));
        var roots=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        roots.init(trust);
        context=SSLContext.getInstance("TLSv1.3");
        context.init(keys.getKeyManagers(),roots.getTrustManagers(),null);
    }

    private static X509Certificate leaf(Path dir,String name) throws IOException,GeneralSecurityException {
        try (var file=Files.newInputStream(dir.resolve(name+".crt"))) {
            var cert=(X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(file);
            cert.checkValidity();
            if (cert.getBasicConstraints()>=0) throw new GeneralSecurityException("Expected a node certificate");
            return cert;
        }
    }

    static InetSocketAddress destination(String host,int port) throws IOException {
        if (host.isBlank() || port<1024 || port>65535) throw new IOException("Missing private endpoint");
        var ip=InetAddress.getByName(host);
        if (!ip.isLoopbackAddress() && !ip.isSiteLocalAddress()) throw new IOException("Use a private endpoint");
        return new InetSocketAddress(ip,port);
    }

    SSLServerSocket bind() throws IOException {
        var server=(SSLServerSocket)context.getServerSocketFactory().createServerSocket();
        try {
            server.setEnabledProtocols(new String[]{"TLSv1.3"});
            server.setNeedClientAuth(true);
            server.bind(address,32);
            return server;
        } catch (IOException failure) { server.close(); throw failure; }
    }

    SSLSocket connect() throws IOException {
        var channel=new Socket();
        try {
            channel.connect(address,1500);
            var socket=(SSLSocket)context.getSocketFactory().createSocket(channel,host,address.getPort(),true);
            socket.setEnabledProtocols(new String[]{"TLSv1.3"});
            var params=socket.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(params);
            authenticate(socket);
            return socket;
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    int authenticate(SSLSocket socket) throws IOException {
        socket.setSoTimeout(3000);
        socket.setTcpNoDelay(true);
        socket.startHandshake();
        var remote=(X509Certificate)socket.getSession().getPeerCertificates()[0];
        int node=peers.indexOf(remote);
        if (node<0) throw new IOException("Unknown access identity");
        try { remote.checkValidity(); }
        catch (GeneralSecurityException invalid) { throw new IOException("Node certificate out of date",invalid); }
        return node;
    }
}
