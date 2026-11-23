package com.hmdp.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;

/**
 * 生成 JWT RS256 密钥对到仓库之外的目录。
 * 用法：java -cp target\classes com.hmdp.tools.KeyGen [目标目录]
 * 默认目录：%USERPROFILE%\.hmdp\keys
 */
public final class KeyGen {

    private static final String PRIVATE_FILE = "jwt_private.pem";
    private static final String PUBLIC_FILE = "jwt_public.pem";

    public static void main(String[] args) throws Exception {
        Path dir = args.length > 0
                ? Paths.get(args[0])
                : Paths.get(System.getProperty("user.home"), ".hmdp", "keys");
        Files.createDirectories(dir);

        Path privatePath = dir.resolve(PRIVATE_FILE);
        Path publicPath = dir.resolve(PUBLIC_FILE);
        if (Files.isRegularFile(privatePath) && Files.isRegularFile(publicPath)) {
            System.out.println("[KeyGen] 已存在，跳过：" + dir.toAbsolutePath());
            return;
        }

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();

        writeBase64(privatePath, keyPair.getPrivate().getEncoded());
        writeBase64(publicPath, keyPair.getPublic().getEncoded());
        System.out.println("[KeyGen] 已生成：" + privatePath.toAbsolutePath());
        System.out.println("[KeyGen] 已生成：" + publicPath.toAbsolutePath());
    }

    private static void writeBase64(Path path, byte[] der) throws IOException {
        String base64 = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der);
        Files.write(path, base64.getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
    }
}
