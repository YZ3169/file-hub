package com.yuzhuo.filehub.common;

import com.yuzhuo.filehub.auth.AuthException;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ResolvableType;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 全局异常处理。分片上传失败时前端要拿到「哪个分片、为什么失败」，
 * 所以这里把异常都收敛成同一个 Result 形状，不让 Spring 默认错误页泄漏出去。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BizException.class)
    public ResponseEntity<Result<Void>> handleBiz(BizException e,
                                                  HandlerMethod handlerMethod,
                                                  HttpServletRequest request) {
        clearProducibleMediaTypes(request);
        log.warn("业务异常 code={} msg={}", e.getCode(), e.getMessage());
        if (isBinaryContentEndpoint(handlerMethod)) {
            return ResponseEntity.status(resolveBinaryErrorStatus(e.getCode()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Result.fail(e.getCode(), e.getMessage()));
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(Result.fail(e.getCode(), e.getMessage()));
    }

    private static boolean isBinaryContentEndpoint(HandlerMethod handlerMethod) {
        if (handlerMethod == null) {
            return false;
        }
        ResolvableType returnType = ResolvableType.forMethodReturnType(handlerMethod.getMethod());
        Class<?> raw = returnType.resolve();
        if (raw == null) {
            return false;
        }
        if (ResponseEntity.class.isAssignableFrom(raw)) {
            Class<?> bodyType = returnType.getGeneric(0).resolve();
            return bodyType != null
                    && (Resource.class.isAssignableFrom(bodyType)
                    || StreamingResponseBody.class.isAssignableFrom(bodyType));
        }
        return Resource.class.isAssignableFrom(raw)
                || StreamingResponseBody.class.isAssignableFrom(raw)
                || SseEmitter.class.isAssignableFrom(raw);
    }

    private static HttpStatus resolveBinaryErrorStatus(int code) {
        if (code == 10005 || code == 43000 || code == 43005 || code == 43011) {
            return HttpStatus.NOT_FOUND;
        }
        if (code == 43014) {
            return HttpStatus.TOO_MANY_REQUESTS;
        }
        if (code == 43012 || code == 50301) {
            return HttpStatus.SERVICE_UNAVAILABLE;
        }
        if ((code >= 20000 && code < 30000) || code >= 50000) {
            return HttpStatus.INTERNAL_SERVER_ERROR;
        }
        return HttpStatus.BAD_REQUEST;
    }

    private static void clearProducibleMediaTypes(HttpServletRequest request) {
        if (request != null) {
            request.removeAttribute(HandlerMapping.PRODUCIBLE_MEDIA_TYPES_ATTRIBUTE);
        }
    }

    /** 认证/授权失败要保持真实 HTTP 状态码，前端才能据此回登录页或提示无权限 */
    @ExceptionHandler(AuthException.class)
    public ResponseEntity<Result<Void>> handleAuth(AuthException e, HttpServletRequest request) {
        clearProducibleMediaTypes(request);
        log.warn("认证异常 code={} msg={}", e.getCode(), e.getMessage());
        return ResponseEntity.status(e.getStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Result.fail(e.getCode(), e.getMessage()));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Result<Void>> handleAccessDenied(AccessDeniedException e, HttpServletRequest request) {
        clearProducibleMediaTypes(request);
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Result.fail(40003, "没有权限执行该操作"));
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<Result<Void>> handleAuthentication(AuthenticationException e, HttpServletRequest request) {
        clearProducibleMediaTypes(request);
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Result.fail(40001, "请先登录"));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Result<Void>> handleValid(MethodArgumentNotValidException e,
                                                    HandlerMethod handlerMethod,
                                                    HttpServletRequest request) {
        clearProducibleMediaTypes(request);
        String msg = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + " " + f.getDefaultMessage())
                .findFirst()
                .orElse("参数校验失败");
        if (isBinaryContentEndpoint(handlerMethod)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Result.fail(10001, msg));
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(Result.fail(10001, msg));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Result<Void>> handleTooLarge(MaxUploadSizeExceededException e, HttpServletRequest request) {
        clearProducibleMediaTypes(request);
        log.warn("上传文件超过大小上限", e);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(Result.fail(20001, "上传文件超过大小上限"));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Result<Void>> handleNotFound(NoResourceFoundException e, HttpServletRequest request) {
        clearProducibleMediaTypes(request);
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Result.fail(40400, "资源不存在"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> handleOther(Exception e, HttpServletRequest request) {
        clearProducibleMediaTypes(request);
        log.error("未预期异常", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Result.fail(50000, "服务内部错误：" + e.getMessage()));
    }
}
