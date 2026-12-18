package com.autota.server.global.common;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ApiResponseTest {
    @Test
    void 성공_코드와_HTTP_상태가_짝을_이룬다() {
        assertEquals("COMMON-200", ApiResponse.ok("x").code());
        assertEquals(HttpStatus.OK, ApiResponse.ok("x").httpStatus());
        assertEquals(HttpStatus.OK, ApiResponse.ok().httpStatus());
        assertEquals("COMMON-201", ApiResponse.created("x").code());
        assertEquals(HttpStatus.CREATED, ApiResponse.created("x").httpStatus());
        assertEquals("COMMON-202", ApiResponse.accepted("x").code());
        assertEquals(HttpStatus.ACCEPTED, ApiResponse.accepted("x").httpStatus());
    }
}
