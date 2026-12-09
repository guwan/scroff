package com.scroff.server.config;

import com.scroff.server.config.ScroffProperties.Https;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.Connector;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;

/**
 * 附加 HTTPS 连接器（默认 8443）。
 *
 * <p>背景：远程控制页依赖 WebCodecs（[SecureContext] API），HTTP+IP 访问时
 * 浏览器不暴露 VideoDecoder。本配置在保留原 HTTP 端口（server.port）的同时
 * 额外挂一个 HTTPS 端口，浏览器通过 https://IP:8443 访问即满足安全上下文。
 *
 * <p>证书为自签 PKCS12（resources/ssl/scroff-https.p12，keytool 生成，
 * SAN 含 192.168.10.49 / localhost）。fat jar 内的 keystore 会被解压到
 * 临时目录再交给 Tomcat。keystore 缺失或 scroff.https.enabled=false 时
 * 仅打 WARN 日志并跳过，不影响启动。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HttpsConnectorConfig implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    private final ScroffProperties props;

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        Https cfg = props.getHttps();
        if (!cfg.isEnabled()) {
            log.info("scroff.https.enabled=false，跳过附加 HTTPS 连接器");
            return;
        }
        File keystore;
        try {
            keystore = resolveKeystoreFile(cfg.getKeystore());
        } catch (Exception e) {
            log.warn("HTTPS keystore 不可用（{}），跳过 HTTPS 连接器，仅提供 HTTP 访问: {}",
                    cfg.getKeystore(), e.getMessage());
            return;
        }

        Connector connector = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
        connector.setPort(cfg.getPort());
        connector.setScheme("https");
        connector.setSecure(true);
        connector.setProperty("SSLEnabled", "true");

        SSLHostConfig ssl = new SSLHostConfig();
        // Tomcat 10.1：keystore 属性在 SSLHostConfigCertificate 上，需显式创建并挂到 SSLHostConfig
        org.apache.tomcat.util.net.SSLHostConfigCertificate cert =
                new org.apache.tomcat.util.net.SSLHostConfigCertificate(ssl,
                        org.apache.tomcat.util.net.SSLHostConfigCertificate.Type.UNDEFINED);
        cert.setCertificateKeystoreFile(keystore.getAbsolutePath());
        cert.setCertificateKeystorePassword(cfg.getPassword());
        cert.setCertificateKeystoreType("PKCS12");
        ssl.addCertificate(cert);
        connector.addSslHostConfig(ssl);

        factory.addAdditionalTomcatConnectors(connector);
        log.info("附加 HTTPS 连接器已注册: https://<host>:{}（自签证书，浏览器首次访问需手动信任）", cfg.getPort());
    }

    /**
     * keystore 来源：classpath（含 fat jar 内）→ 解压到临时文件；
     * 若配置的是绝对/相对文件路径且文件存在 → 直接使用。
     */
    private File resolveKeystoreFile(String location) throws Exception {
        File direct = new File(location);
        if (direct.isFile()) {
            return direct;
        }
        ClassPathResource resource = new ClassPathResource(location);
        if (!resource.exists()) {
            throw new IllegalStateException("classpath 与文件系统都找不到 keystore: " + location);
        }
        File tmp = Files.createTempFile("scroff-https-", ".p12").toFile();
        tmp.deleteOnExit();
        try (InputStream in = resource.getInputStream()) {
            Files.copy(in, tmp.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return tmp;
    }
}
