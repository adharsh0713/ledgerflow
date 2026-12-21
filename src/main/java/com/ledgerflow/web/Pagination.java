package com.ledgerflow.web;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

/**
 * Phase 3: one place where client-controlled paging is bounded.
 * Page size is clamped to {@value #MAX_PAGE_SIZE} (never 400, never an
 * unbounded list): a request for more gets the max, silently, so existing
 * console calls with size=100 keep working and size=1000000 cannot OOM
 * the response. Negative pages become 0; sizes below 1 become the
 * default. Documented in docs/API.md.
 */
public final class Pagination {

    /** Maximum page size on any list endpoint. */
    public static final int MAX_PAGE_SIZE = 100;
    /** Default page size when the client passes 0 or a negative size. */
    public static final int DEFAULT_PAGE_SIZE = 20;

    private Pagination() {}

    public static Pageable of(int page, int size) {
        return of(page, size, Sort.unsorted());
    }

    public static Pageable of(int page, int size, Sort sort) {
        int safePage = Math.max(0, page);
        int safeSize = size < 1 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);
        return PageRequest.of(safePage, safeSize, sort);
    }
}
