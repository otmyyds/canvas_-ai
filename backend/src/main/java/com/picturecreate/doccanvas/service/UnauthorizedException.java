package com.picturecreate.doccanvas.service;

/** 未认证或认证已失效；统一由 ErrorHandler 转成 401。 */
public class UnauthorizedException extends RuntimeException {

    public UnauthorizedException(String message) {
        super(message);
    }
}
