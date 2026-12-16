package com.ledgerflow.repository;

import com.ledgerflow.domain.JournalEntryLine;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface JournalEntryLineRepository extends JpaRepository<JournalEntryLine, UUID> {
}
