package com.hmdp.config;

import cn.hutool.core.io.resource.ResourceUtil;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * JWT RS256 非对称签名配置。
 * 私钥只用于签名，公钥只用于验签，均在类路径 keys/ 目录下维护，
 * 保证重启后 token 仍可校验（私钥不落盘到代码逻辑中，仅以资源文件存在）。
 */
@Configuration
public class JwtConfig {

    @Bean
    public KeyPair jwtKeyPair() throws Exception {
        String privateBase64 = strip(ResourceUtil.readUtf8Str("keys/jwt_private.pem"));
        String publicBase64 = strip(ResourceUtil.readUtf8Str("keys/jwt_public.pem"));
        KeyFactory keyFactory = KeyFactory.getInstance("RSA");
        PrivateKey privateKey = keyFactory.generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateBase64)));
        PublicKey publicKey = keyFactory.generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(publicBase64)));
        return new KeyPair(publicKey, privateKey);
    }

    private String strip(String content) {
        return content.replaceAll("\\s", "");
    }
}
