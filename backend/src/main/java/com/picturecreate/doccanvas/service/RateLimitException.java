package com.picturecreate.doccanvas.service;

/**
 * 请求过于频繁或登录失败次数过多。
 * 由 ErrorHandler 映射为 HTTP 429。
 */
public class RateLimitException extends RuntimeException {

    public RateLimitException(String message) {
        super(message);
    }
}
