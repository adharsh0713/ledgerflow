package com.ledgerflow.repository;

import com.ledgerflow.domain.StatementImport;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface StatementImportRepository extends JpaRepository<StatementImport, UUID> {
    Optional<StatementImport> findByTenantIdAndFileHash(UUID tenantId, String fileHash);
    Optional<StatementImport> findByTenantIdAndId(UUID tenantId, UUID id);

    long countByTenantId(UUID tenantId);

    /**
     * import list, newest first, keyset-paged on
     * (createdAt, id) like the payments timeline. Imports are
     * tenant-level (no merchant column), so there is no merchant
     * filter; access is gated by reconciliation.read in the service,
     * exactly like the import detail read.
     */
    @Query("select i from StatementImport i where i.tenantId = :tenantId "
         + "and (:status is null or i.status = :status) "
         + "order by i.createdAt desc, i.id desc")
    List<StatementImport> findListFirst(@Param("tenantId") UUID tenantId,
                                        @Param("status") String status,
                                        Pageable pageable);

    /** Next keyset page: strictly after the cursor row in desc order. */
    @Query("select i from StatementImport i where i.tenantId = :tenantId "
         + "and (:status is null or i.status = :status) "
         + "and ((i.createdAt < :createdAt) or (i.createdAt = :createdAt and i.id < :id)) "
         + "order by i.createdAt desc, i.id desc")
    List<StatementImport> findListAfter(@Param("tenantId") UUID tenantId,
                                        @Param("status") String status,
                                        @Param("createdAt") Instant createdAt,
                                        @Param("id") UUID id,
                                        Pageable pageable);
}
