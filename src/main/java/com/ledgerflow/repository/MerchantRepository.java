package com.ledgerflow.repository;

import com.ledgerflow.domain.Merchant;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface MerchantRepository extends JpaRepository<Merchant, UUID> {
    boolean existsByMerchantCode(String merchantCode);
    Optional<Merchant> findByMerchantCode(String merchantCode);
}
