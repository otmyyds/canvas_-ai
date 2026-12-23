package com.picturecreate.doccanvas.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.picturecreate.doccanvas.api.dto.AuthDtos.AuthResponse;
import com.picturecreate.doccanvas.api.dto.AuthDtos.UserInfo;
import com.picturecreate.doccanvas.service.SetupService;

@ExtendWith(MockitoExtension.class)
@DisplayName("本地轻量版初始化接口仅允许本机")
class SetupControllerTest {

    @Mock
    private SetupService setupService;

    private MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(new SetupController(setupService))
                .setControllerAdvice(new ErrorHandler())
                .build();
    }

    private static final String BODY = """
            {"email":"admin@doccanvas.com","displayName":"Admin","password":"secret123"}
            """;

    @Test
    @DisplayName("非回环地址调用初始化返回 401 且不进入业务层")
    void rejectsNonLoopback() throws Exception {
        mvc().perform(post("/api/setup/admin")
                        .with(request -> {
                            request.setRemoteAddr("192.168.1.20");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("仅允许本机初始化管理员"));
        verifyNoInteractions(setupService);
    }

    @Test
    @DisplayName("本机回环地址允许初始化管理员")
    void allowsLoopback() throws Exception {
        given(setupService.createAdmin(any())).willReturn(
                new AuthResponse("access", "refresh", new UserInfo("admin@doccanvas.com", "Admin")));
        mvc().perform(post("/api/setup/admin")
                        .with(request -> {
                            request.setRemoteAddr("127.0.0.1");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.token").value("access"));
    }
}
