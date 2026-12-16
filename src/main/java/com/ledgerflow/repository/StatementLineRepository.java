package com.ledgerflow.repository;

import com.ledgerflow.domain.StatementLine;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface StatementLineRepository extends JpaRepository<StatementLine, UUID> {
}
