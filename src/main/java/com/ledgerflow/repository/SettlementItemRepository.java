package com.ledgerflow.repository;

import com.ledgerflow.domain.SettlementItem;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface SettlementItemRepository extends JpaRepository<SettlementItem, UUID> {
}
