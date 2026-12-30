package com.ledgerflow.service;

import com.ledgerflow.domain.Merchant;
import com.ledgerflow.domain.TenantEntitlement;
import com.ledgerflow.dto.Dtos.CreateMerchantRequest;
import com.ledgerflow.dto.Dtos.MerchantResponse;
import com.ledgerflow.dto.Dtos.PageResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.MerchantRepository;
import com.ledgerflow.repository.TenantEntitlementRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.MerchantScopeService;
import com.ledgerflow.security.Permissions;
import com.ledgerflow.security.SandboxLimits;
import com.ledgerflow.security.TenantContextHolder;
import com.ledgerflow.security.TenantContextResolver;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class MerchantService {

    private final MerchantRepository merchantRepository;
    private final AuditService auditService;
    private final TenantContextResolver resolver;
    private final AuthorizationService authz;
    private final MerchantScopeService scope;
    private final TenantEntitlementRepository entitlementRepository;

    public MerchantService(MerchantRepository merchantRepository, AuditService auditService,
                           TenantContextResolver resolver, AuthorizationService authz,
                           MerchantScopeService scope,
                           TenantEntitlementRepository entitlementRepository) {
        this.merchantRepository = merchantRepository;
        this.auditService = auditService;
        this.resolver = resolver;
        this.authz = authz;
        this.scope = scope;
        this.entitlementRepository = entitlementRepository;
    }

    @Transactional
    public MerchantResponse create(CreateMerchantRequest req) {
        UUID tenantId = resolver.resolveTenantId();
        authz.requireWrite(tenantId, Permissions.MERCHANTS_CREATE);
        authz.requireSandboxCapacity(tenantId, "merchants",
            merchantRepository.countByTenantId(tenantId), SandboxLimits.MAX_MERCHANTS);
        TenantEntitlement ent = entitlementRepository.findByTenantId(tenantId).orElse(null);
        if (ent != null && ent.getMaxMerchants() != null
                && merchantRepository.countByTenantId(tenantId) >= ent.getMaxMerchants()) {
            throw ApiException.conflict(
                "Tenant merchant limit reached (" + ent.getMaxMerchants() + ")");
        }
        if (merchantRepository.existsByTenantIdAndMerchantCode(tenantId, req.merchantCode())) {
            throw ApiException.conflict("Merchant code already exists: " + req.merchantCode());
        }
        Merchant merchant = new Merchant();
        merchant.setTenantId(tenantId);
        merchant.setMerchantCode(req.merchantCode());
        merchant.setName(req.name());
        merchant.setEmail(req.email());
        merchant = merchantRepository.save(merchant);
        auditService.log("MERCHANT_CREATED", "Merchant", merchant.getId().toString(),
            "Merchant " + merchant.getMerchantCode() + " created");
        return toResponse(merchant);
    }

    /** Merchant update (name/email/status) for tenant admins and managers. */
    @Transactional
    public MerchantResponse update(UUID id, String name, String email, String status) {
        UUID tenantId = resolver.resolveTenantId();
        authz.requireWrite(tenantId, Permissions.MERCHANTS_UPDATE);
        Merchant merchant = getOrThrow(id);
        if (name != null && !name.isBlank()) merchant.setName(name);
        if (email != null) merchant.setEmail(email);
        if (status != null) {
            if (!"ACTIVE".equals(status) && !"SUSPENDED".equals(status)) {
                throw ApiException.badRequest("Unknown merchant status: " + status);
            }
            merchant.setStatus(status);
        }
        merchant = merchantRepository.save(merchant);
        auditService.log("MERCHANT_UPDATED", "Merchant", merchant.getId().toString(),
            "Merchant " + merchant.getMerchantCode() + " updated");
        return toResponse(merchant);
    }

    @Transactional(readOnly = true)
    public Merchant getOrThrow(UUID id) {
        UUID tenantId = resolver.resolveTenantId();
        Merchant merchant = merchantRepository.findByTenantIdAndId(tenantId, id)
            .orElseThrow(() -> ApiException.notFound("Merchant " + id));
        scope.requireMerchantAccess(tenantId, id);
        return merchant;
    }

    @Transactional(readOnly = true)
    public MerchantResponse get(UUID id) {
        UUID tenantId = resolver.resolveTenantId();
        authz.requirePermission(tenantId, Permissions.MERCHANTS_READ);
        return toResponse(getOrThrow(id));
    }

    /** Paginated merchant list, same PageResponse shape as the payments list.
     *  Merchant viewers see only their assigned merchants. */
    @Transactional(readOnly = true)
    public PageResponse<MerchantResponse> list(Pageable pageable) {
        UUID tenantId = resolver.resolveTenantId();
        authz.requirePermission(tenantId, Permissions.MERCHANTS_READ);
        Set<UUID> allowed = scope.assignedMerchantIds(tenantId);
        Page<Merchant> page;
        if (allowed != null) {
            List<Merchant> all = allowed.isEmpty() ? List.of()
                : merchantRepository.findAllById(allowed).stream()
                    .filter(m -> tenantId.equals(m.getTenantId())).toList();
            int from = (int) Math.min(pageable.getOffset(), all.size());
            int to = Math.min(from + pageable.getPageSize(), all.size());
            page = new org.springframework.data.domain.PageImpl<>(
                all.subList(from, to), pageable, all.size());
        } else {
            page = merchantRepository.findByTenantId(tenantId, pageable);
        }
        return new PageResponse<>(page.map(MerchantService::toResponse).getContent(),
            page.getNumber(), page.getSize(), page.getTotalElements(), page.getTotalPages());
    }

    public static MerchantResponse toResponse(Merchant m) {
        return new MerchantResponse(m.getId(), m.getMerchantCode(), m.getName(),
            m.getEmail(), m.getStatus(), m.getCreatedAt());
    }
}
