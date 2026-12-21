package com.ledgerflow.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Phase 3: client-controlled page size is clamped to 100, never 400, never unbounded. */
class PaginationTest {

    @Test
    void oversizedPageIsClampedToMax() {
        assertEquals(100, Pagination.of(0, 1_000_000).getPageSize());
        assertEquals(100, Pagination.of(0, 101).getPageSize());
    }

    @Test
    void normalSizesPassThrough() {
        assertEquals(20, Pagination.of(0, 20).getPageSize());
        assertEquals(100, Pagination.of(0, 100).getPageSize());
        assertEquals(2, Pagination.of(2, 20).getPageNumber());
    }

    @Test
    void negativePageBecomesZeroAndNonPositiveSizeBecomesDefault() {
        assertEquals(0, Pagination.of(-3, 20).getPageNumber());
        assertEquals(Pagination.DEFAULT_PAGE_SIZE, Pagination.of(0, 0).getPageSize());
        assertEquals(Pagination.DEFAULT_PAGE_SIZE, Pagination.of(0, -5).getPageSize());
    }
}
