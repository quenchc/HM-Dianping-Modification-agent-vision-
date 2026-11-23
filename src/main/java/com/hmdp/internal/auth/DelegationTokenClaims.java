package com.hmdp.internal.auth;

import lombok.AllArgsConstructor;
import lombok.Getter;

import java.time.Instant;
import java.util.List;

/** 委托令牌解析后的可信声明。userId 只从这里取，绝不从工具参数取。 */
@Getter
@AllArgsConstructor
public class DelegationTokenClaims {

    private final Long userId;
    private final String sessionId;
    private final List<String> scopes;
    private final String jti;
    private final Instant expiresAt;
}
