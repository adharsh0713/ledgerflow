package com.ledgerflow.service;

import com.ledgerflow.domain.Merchant;
import com.ledgerflow.dto.Dtos.CreateMerchantRequest;
import com.ledgerflow.dto.Dtos.MerchantResponse;
import com.ledgerflow.dto.Dtos.PageResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.MerchantRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class MerchantService {

    private final MerchantRepository merchantRepository;
    private final AuditService auditService;

    public MerchantService(MerchantRepository merchantRepository, AuditService auditService) {
        this.merchantRepository = merchantRepository;
        this.auditService = auditService;
    }

    @Transactional
    public MerchantResponse create(CreateMerchantRequest req) {
        if (merchantRepository.existsByMerchantCode(req.merchantCode())) {
            throw ApiException.conflict("Merchant code already exists: " + req.merchantCode());
        }
        Merchant merchant = new Merchant();
        merchant.setMerchantCode(req.merchantCode());
        merchant.setName(req.name());
        merchant.setEmail(req.email());
        merchant = merchantRepository.save(merchant);
        auditService.log("MERCHANT_CREATED", "Merchant", merchant.getId().toString(),
            "Merchant " + merchant.getMerchantCode() + " created");
        return toResponse(merchant);
    }

    @Transactional(readOnly = true)
    public Merchant getOrThrow(UUID id) {
        return merchantRepository.findById(id)
            .orElseThrow(() -> ApiException.notFound("Merchant " + id));
    }

    @Transactional(readOnly = true)
    public MerchantResponse get(UUID id) {
        return toResponse(getOrThrow(id));
    }

    /** Paginated merchant list, same PageResponse shape as the payments list. */
    @Transactional(readOnly = true)
    public PageResponse<MerchantResponse> list(Pageable pageable) {
        Page<Merchant> page = merchantRepository.findAll(pageable);
        return new PageResponse<>(page.map(MerchantService::toResponse).getContent(),
            page.getNumber(), page.getSize(), page.getTotalElements(), page.getTotalPages());
    }

    public static MerchantResponse toResponse(Merchant m) {
        return new MerchantResponse(m.getId(), m.getMerchantCode(), m.getName(),
            m.getEmail(), m.getStatus(), m.getCreatedAt());
    }
}
