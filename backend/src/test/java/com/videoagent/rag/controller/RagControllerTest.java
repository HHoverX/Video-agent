package com.videoagent.rag.controller;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.videoagent.common.exception.ErrorCode;
import com.videoagent.common.exception.GlobalExceptionHandler;
import com.videoagent.common.exception.VideoAgentException;
import com.videoagent.rag.entity.RagIndexStatus;
import com.videoagent.rag.entity.VideoRagIndexEntity;
import com.videoagent.rag.service.RagIndexService;
import com.videoagent.security.CurrentUserAccessor;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RagControllerTest {

    private final RagIndexService ragIndexService = mock(RagIndexService.class);
    private final CurrentUserAccessor currentUser = mock(CurrentUserAccessor.class);
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        when(currentUser.userId()).thenReturn(5L);
        mockMvc = MockMvcBuilders.standaloneSetup(
                new RagIndexController(ragIndexService, currentUser)
            )
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();
    }

    @Test
    void shouldReturnRagStatus() throws Exception {
        VideoRagIndexEntity index = new VideoRagIndexEntity();
        index.setStatus(RagIndexStatus.NOT_BUILT.name());
        index.setChunkCount(0);
        when(ragIndexService.getStatus(7L, 5L)).thenReturn(index);

        mockMvc.perform(get("/api/videos/7/rag/status"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.mode").doesNotExist())
            .andExpect(jsonPath("$.transcript" + "Chars").doesNotExist())
            .andExpect(jsonPath("$.status").value("NOT_BUILT"))
            .andExpect(jsonPath("$.chunkCount").value(0));
    }

    @Test
    void shouldBuildIndex() throws Exception {
        VideoRagIndexEntity index = new VideoRagIndexEntity();
        index.setStatus(RagIndexStatus.READY.name());
        index.setChunkCount(3);
        when(ragIndexService.buildIndex(7L, 5L)).thenReturn(index);

        mockMvc.perform(post("/api/videos/7/rag/index"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.mode").doesNotExist())
            .andExpect(jsonPath("$.status").value("READY"));
    }


    @Test
    void shouldReturn404ForForeignVideoStatus() throws Exception {
        when(ragIndexService.getStatus(7L, 5L))
            .thenThrow(new VideoAgentException(ErrorCode.VIDEO_NOT_FOUND));

        mockMvc.perform(get("/api/videos/7/rag/status"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("VIDEO_NOT_FOUND"));
    }
}
