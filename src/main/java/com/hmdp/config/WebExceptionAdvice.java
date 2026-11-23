package com.hmdp.config;

import com.hmdp.dto.Result;
import com.hmdp.seckill.SeckillAccessDeniedException;
import com.hmdp.seckill.SeckillUnauthorizedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Slf4j
@RestControllerAdvice
public class WebExceptionAdvice {

    @ExceptionHandler(SeckillUnauthorizedException.class)
    public ResponseEntity<Result> handleUnauthorized(SeckillUnauthorizedException e) {
        return ResponseEntity.status(401).body(Result.fail("请先登录"));
    }

    @ExceptionHandler(SeckillAccessDeniedException.class)
    public ResponseEntity<Result> handleAccessDenied(SeckillAccessDeniedException e) {
        return ResponseEntity.status(403).body(Result.fail("无权查看该请求"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public Result handleIllegalArgument(IllegalArgumentException e) {
        log.warn("参数错误：{}", e.getMessage());
        return Result.fail(e.getMessage());
    }

    @ExceptionHandler(RuntimeException.class)
    public Result handleRuntimeException(RuntimeException e) {
        log.error(e.toString(), e);
        return Result.fail("服务器异常");
    }
}
