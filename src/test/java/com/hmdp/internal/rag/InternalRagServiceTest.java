package com.hmdp.internal.rag;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmdp.entity.RagFaq;
import com.hmdp.entity.Shop;
import com.hmdp.internal.api.InternalApiException;
import com.hmdp.internal.dto.RagDocDto;
import com.hmdp.internal.dto.RagDocPage;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.mapper.RagDocumentMapper;
import com.hmdp.mapper.RagFaqMapper;
import com.hmdp.mapper.ShopMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InternalRagServiceTest {

    @Mock
    private ShopMapper shopMapper;
    @Mock
    private BlogMapper blogMapper;
    @Mock
    private RagFaqMapper ragFaqMapper;
    @Mock
    private RagDocumentMapper ragDocumentMapper;

    @InjectMocks
    private InternalRagService service;

    @Test
    void shopDocsContainSearchableFieldsAndMetadata() {
        ReflectionTestUtils.setField(service, "city", "上海");
        Shop shop = new Shop()
                .setId(12L)
                .setName("蜀香园")
                .setTypeId(3L)
                .setArea("陆家嘴")
                .setAddress("某路 1 号")
                .setAvgPrice(88L)
                .setScore(48)
                .setOpenHours("10:00-22:00")
                .setSold(100)
                .setComments(20)
                .setUpdateTime(LocalDateTime.of(2026, 11, 24, 10, 0));
        Page<Shop> page = new Page<>(1, 10);
        page.setRecords(Collections.singletonList(shop));
        page.setTotal(1);
        when(shopMapper.selectPage(any(), any())).thenReturn(page);

        RagDocPage result = service.docs("shop", null, 1, 10);

        assertEquals(1, result.getItems().size());
        assertFalse(result.isHasMore());
        RagDocDto doc = result.getItems().get(0);
        assertEquals("shop", doc.getDocType());
        assertEquals(12L, doc.getSourceId());
        assertEquals("2026-11-24T10:00:00", doc.getUpdatedAt());
        assertTrue(doc.getContent().contains("蜀香园"));
        assertTrue(doc.getContent().contains("人均：88 元"));
        assertEquals("上海", doc.getMeta().get("city"));
        assertEquals(4.8, doc.getMeta().get("score"));
    }

    @Test
    void faqDocsUseQuestionAsTitle() {
        RagFaq faq = new RagFaq()
                .setId(4L)
                .setQuestion("券怎么用？")
                .setAnswer("结算时选择可用券。")
                .setCategory("voucher")
                .setStatus(1)
                .setUpdatedAt(LocalDateTime.of(2026, 11, 24, 9, 0));
        Page<RagFaq> page = new Page<>(1, 10);
        page.setRecords(Collections.singletonList(faq));
        page.setTotal(1);
        when(ragFaqMapper.selectPage(any(), any())).thenReturn(page);

        RagDocPage result = service.docs("faq", null, 1, 10);
        assertEquals("券怎么用？", result.getItems().get(0).getMeta().get("title"));
        assertEquals("voucher", result.getItems().get(0).getMeta().get("category"));
    }

    @Test
    void rejectsUnknownTypeAndBadPaging() {
        assertThrows(InternalApiException.class, () -> service.docs("video", null, 1, 10));
        assertThrows(InternalApiException.class, () -> service.docs("shop", null, 0, 10));
        assertThrows(InternalApiException.class, () -> service.docs("shop", null, 1, 201));
        assertThrows(InternalApiException.class,
                () -> service.docs("shop", "not-a-time", 1, 10));
    }

    @Test
    void singleDocReturnsNullWhenSourceMissing() {
        when(shopMapper.selectById(99L)).thenReturn(null);
        assertEquals(null, service.doc("shop", 99L));
    }
}
