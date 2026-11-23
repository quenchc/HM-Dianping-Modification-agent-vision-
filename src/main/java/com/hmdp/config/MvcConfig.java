package com.hmdp.config;

import com.hmdp.utils.LoginInterceptor;
import com.hmdp.utils.RefreshTokenInterceptor;
import com.hmdp.utils.JwtUtil;
import com.hmdp.utils.DeviceSessionService;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import javax.annotation.Resource;

@Configuration
public class MvcConfig implements WebMvcConfigurer {
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private JwtUtil jwtUtil;

    @Resource
    private DeviceSessionService deviceSessionService;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {

        registry.addInterceptor(new LoginInterceptor())
                .excludePathPatterns(
                        "/",
                        "/shop/**",
                        "/voucher/**",
                        "/upload/**",
                        "/shop-type/**",
                        "/user/code",
                        "/user/login",
                        "/user/refresh",
                        "/blog/hot",
                        "/stats/**",
                        // 健康检查与错误页不应要求登录，否则 G0 的 /actuator/health 会返回 401
                        "/actuator/**",
                        "/error"
                ).order(1);
        registry.addInterceptor(new RefreshTokenInterceptor(jwtUtil, deviceSessionService)).addPathPatterns("/**").order(0);
    }
}
