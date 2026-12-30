package com.remond.speechgateway.provider.atd.store;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import static com.remond.speechgateway.provider.atd.store.StoreException.Reason.CONFIGURATION;

/** 由启动器通过私有管道传入一行凭据，仅在当前 JVM 内保留，不向下游模型进程传递。 */
final class CredentialInput {
    private static String binding, secret;
    private CredentialInput() {}

    static synchronized String readOnce(String keyName) {
        if (binding==null) {
            if (System.console()!=null) throw new StoreException(CONFIGURATION);
            binding=keyName;
            secret=readBounded(System.in,3000);
        }
        if (!binding.equals(keyName) || secret==null) throw new StoreException(CONFIGURATION);
        return secret;
    }

    // 管道未送入完整一行时让建呼明确失败。只允许一次读取，不为每通电话创建等待者。
    static String readBounded(InputStream input,long timeoutMs) {
        var task=new FutureTask<>(()->read(input));
        var thread=new Thread(task,"atd-credential-input");
        thread.setDaemon(true);
        thread.start();
        try {
            return task.get(timeoutMs,TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StoreException(CONFIGURATION);
        } catch (ExecutionException | TimeoutException e) {
            throw new StoreException(CONFIGURATION);
        } finally { task.cancel(true); }
    }

    static String read(InputStream input) {
        byte[] buffer=new byte[4096];
        try {
            int n=0;
            for (int c; (c=input.read())!=-1 && c!='\n';) {
                if (c<33 || c>126 || n>=buffer.length) throw new StoreException(CONFIGURATION);
                buffer[n++]=(byte)c;
            }
            if (n==0) throw new StoreException(CONFIGURATION);
            return new String(buffer,0,n,StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new StoreException(CONFIGURATION);
        } finally { Arrays.fill(buffer,(byte)0); }
    }
}
