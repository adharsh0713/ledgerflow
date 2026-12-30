package com.ledgerflow.service;

import com.ledgerflow.domain.AppUser;
import com.ledgerflow.domain.TenantEntitlement;
import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.dto.Dtos.CreateMerchantRequest;
import com.ledgerflow.dto.Dtos.CreatePaymentRequest;
import com.ledgerflow.dto.Dtos.CreateSettlementRequest;
import com.ledgerflow.dto.Dtos.PaymentActionRequest;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.TenantEntitlementRepository;
import com.ledgerflow.repository.TenantMembershipRepository;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.security.ApiRateLimiter;
import com.ledgerflow.security.LedgerFlowPrincipal;
import com.ledgerflow.security.SandboxLimits;
import com.ledgerflow.security.TenantContextHolder;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/**
 * Per-visitor demo sandbox (V10): replaces the seeded public demo
 * logins. {@code POST /api/v1/demo/sandbox} creates a fresh sandbox
 * tenant for the visitor, seeds it with sample data through the
 * application's own services (so every journal entry balances and
 * every business rule applies, exactly like FixtureService), and
 * issues the same cookie session + CSRF token a login would.
 *
 * <p>The sandbox operator user has a random username and a random
 * password that are never returned, logged or shown: the session
 * cookie is the only credential, so there is nothing to share, guess
 * or spam with. The user holds OPERATIONS_MANAGER in the sandbox
 * tenant only — no platform role, no membership anywhere else — so
 * tenant isolation is the existing scoping, unchanged.
 *
 * <p>Abuse bounds ({@link SandboxLimits}): creation is rate-limited
 * per client IP, the tenant expires after 24 h (cleanup worker
 * purges it; an expired session stops authenticating), and the
 * merchant/payment/import creation paths enforce row caps inside a
 * sandbox. The entitlement row mirrors the caps (merchants, users,
 * import rows) so the plan view tells the same story.
 *
 * <p>Orchestration runs in NO transaction of its own: each service
 * call commits on its own, with the sandbox tenant pinned in
 * {@link TenantContextHolder} before the call so the connection
 * checkout carries the right RLS context (the FixtureService
 * pattern). The caller's authentication — a real user clicking
 * "Try the demo" while signed in, say — is saved, replaced with the
 * sandbox operator principal for seeding, and restored afterwards,
 * so seeding is authorised as the sandbox operator and never as the
 * visitor's real account. If seeding fails part-way, the half-built
 * sandbox is expired and purged immediately instead of lingering.
 */
@Service
public class SandboxService {

    private static final Logger log = LoggerFactory.getLogger(SandboxService.class);
    private static final char[] SUFFIX_ALPHABET =
        "abcdefghijklmnopqrstuvwxyz0123456789".toCharArray();

    private final TenantAdminService tenantAdminService;
    private final MerchantService merchantService;
    private final PaymentService paymentService;
    private final SettlementService settlementService;
    private final ReconciliationService reconciliationService;
    private final AuthService authService;
    private final AuditService auditService;
    private final SandboxCleanupWorker cleanupWorker;
    private final TenantRepository tenantRepository;
    private final TenantEntitlementRepository entitlementRepository;
    private final AppUserRepository userRepository;
    private final TenantMembershipRepository membershipRepository;
    private final PasswordEncoder passwordEncoder;
    private final ApiRateLimiter rateLimiter;
    private final Clock clock;

    public SandboxService(TenantAdminService tenantAdminService,
                          MerchantService merchantService,
                          PaymentService paymentService,
                          SettlementService settlementService,
                          ReconciliationService reconciliationService,
                          AuthService authService,
                          AuditService auditService,
                          SandboxCleanupWorker cleanupWorker,
                          TenantRepository tenantRepository,
                          TenantEntitlementRepository entitlementRepository,
                          AppUserRepository userRepository,
                          TenantMembershipRepository membershipRepository,
                          PasswordEncoder passwordEncoder,
                          ApiRateLimiter rateLimiter,
                          Clock clock) {
        this.tenantAdminService = tenantAdminService;
        this.merchantService = merchantService;
        this.paymentService = paymentService;
        this.settlementService = settlementService;
        this.reconciliationService = reconciliationService;
        this.authService = authService;
        this.auditService = auditService;
        this.cleanupWorker = cleanupWorker;
        this.tenantRepository = tenantRepository;
        this.entitlementRepository = entitlementRepository;
        this.userRepository = userRepository;
        this.membershipRepository = membershipRepository;
        this.passwordEncoder = passwordEncoder;
        this.rateLimiter = rateLimiter;
        this.clock = clock;
    }

    /**
     * Creates, seeds and signs the visitor into a new sandbox.
     * Returns the login-shaped result (session + CSRF) for the
     * controller to set as the LF_SESSION cookie.
     */
    public AuthService.LoginResult createSandbox(HttpServletRequest req) {
        String ip = AuthService.clientIp(req);
        if (!rateLimiter.tryAcquire("demo-sandbox:" + ip,
                SandboxLimits.MAX_CREATIONS_PER_IP, SandboxLimits.CREATION_WINDOW)) {
            throw ApiException.withCode(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                "Too many demo sandboxes from this address; try again later");
        }

        Authentication previousAuth = SecurityContextHolder.getContext().getAuthentication();
        UUID previousTenant = TenantContextHolder.getRaw();
        UUID tenantId = null;
        try {
            // No principal while the tenant is created, so the visitor's
            // real account (if signed in) never becomes its owner.
            SecurityContextHolder.clearContext();
            TenantContextHolder.clear();

            String suffix = randomSuffix();
            Instant expiresAt = Instant.now(clock).plus(SandboxLimits.TTL);
            var tenant = tenantAdminService.createSandboxTenant(
                "sandbox-" + suffix, "Demo sandbox", expiresAt);
            tenantId = tenant.id();
            applySandboxEntitlement(tenantId);

            AppUser user = createSandboxUser(suffix);
            TenantMembership membership = new TenantMembership();
            membership.setTenantId(tenantId);
            membership.setUserId(user.getId());
            membership.setRole("OPERATIONS_MANAGER");
            membership.setStatus("ACTIVE");
            membershipRepository.save(membership);

            // Seed as the sandbox operator, in the sandbox tenant.
            TenantContextHolder.set(tenantId);
            LedgerFlowPrincipal principal = LedgerFlowPrincipal.forUser(
                user.getId(), user.getUsername(), user.getEmail(), user.getDisplayName(),
                user.getPasswordHash(), true, List.of(),
                List.of(new LedgerFlowPrincipal.MembershipView(
                    tenantId, tenant.slug(), tenant.name(),
                    "OPERATIONS_MANAGER", "ACTIVE")));
            SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                    principal, null, principal.getAuthorities()));

            seedSampleData(suffix);
            auditService.logRich("SANDBOX_CREATED", "Tenant", tenantId.toString(),
                "Demo sandbox created, expires " + expiresAt,
                tenantId, "SUCCESS", null, null);
            AuthService.LoginResult result = authService.issueSession(user, req);
            log.info("SANDBOX_CREATED tenant_id={} slug={} expires_at={}",
                tenantId, tenant.slug(), expiresAt);
            return result;
        } catch (RuntimeException e) {
            if (tenantId != null) {
                expireAndPurgeQuietly(tenantId);
            }
            throw e;
        } finally {
            if (previousAuth == null) SecurityContextHolder.clearContext();
            else SecurityContextHolder.getContext().setAuthentication(previousAuth);
            if (previousTenant == null) TenantContextHolder.clear();
            else TenantContextHolder.set(previousTenant);
        }
    }

    private void applySandboxEntitlement(UUID tenantId) {
        TenantEntitlement ent = entitlementRepository.findByTenantId(tenantId)
            .orElseGet(() -> {
                TenantEntitlement e = new TenantEntitlement();
                e.setTenantId(tenantId);
                return e;
            });
        ent.setPlanCode("SANDBOX");
        ent.setMaxMerchants((int) SandboxLimits.MAX_MERCHANTS);
        ent.setMaxUsers(1);
        ent.setMaxImportRows(SandboxLimits.MAX_IMPORT_ROWS);
        ent.setMonthlyTransactionLimit((int) SandboxLimits.MAX_PAYMENTS);
        entitlementRepository.save(ent);
    }

    private AppUser createSandboxUser(String suffix) {
        AppUser user = new AppUser();
        user.setUsername("sandbox-" + suffix);
        user.setEmail("sandbox-" + suffix + "@sandbox.ledgerflow.invalid");
        user.setDisplayName("Demo operator");
        // Random password, hashed and never returned: the session
        // cookie issued below is the only way in.
        user.setPasswordHash(passwordEncoder.encode(AuthService.randomToken()));
        user.setStatus("ACTIVE");
        return userRepository.save(user);
    }

    /** A half-built sandbox must not linger until its TTL. */
    private void expireAndPurgeQuietly(UUID tenantId) {
        try {
            SecurityContextHolder.clearContext();
            tenantRepository.findById(tenantId).ifPresent(t -> {
                t.setExpiresAt(Instant.now(clock).minusSeconds(1));
                tenantRepository.save(t);
            });
            cleanupWorker.purgeTenant(tenantId);
        } catch (RuntimeException cleanupFailure) {
            // The hourly worker will purge it after expiry instead.
            log.warn("SANDBOX_FAILURE_CLEANUP_FAILED tenant_id={} error={}",
                tenantId, cleanupFailure.toString());
        }
    }

    /**
     * Sample data, all through the service layer: 3 merchants,
     * 8 payments across states (created / authorized / captured /
     * partially refunded / refunded), one settlement batch for the
     * first merchant, and one statement import that matches most
     * rows and leaves two exceptions to resolve. The console is
     * alive on first load: overview aggregates, ledger, settlement
     * and exception queue all have something real to show.
     */
    private void seedSampleData(String suffix) {
        UUID acme = merchantService.create(new CreateMerchantRequest(
            "ACME-RETAIL", "Acme Retail", "ops@acme.example")).id();
        UUID globex = merchantService.create(new CreateMerchantRequest(
            "GLOBEX-STORE", "Globex Store", "ops@globex.example")).id();
        UUID innotech = merchantService.create(new CreateMerchantRequest(
            "INNOTECH-LABS", "Innotech Labs", "ops@innotech.example")).id();

        String key = "sandbox-" + suffix + "-";
        captured(acme, "PAY-DEMO-1001", 125_000, key);
        captured(acme, "PAY-DEMO-1002", 49_900, key);
        UUID partial = captured(acme, "PAY-DEMO-1003", 250_000, key);
        paymentService.refund(partial, new PaymentActionRequest(50_000L, false),
            key + "refund-1003");

        captured(globex, "PAY-DEMO-2001", 75_000, key);
        UUID authorized = create(globex, "PAY-DEMO-2002", 19_900, key);
        paymentService.authorize(authorized, new PaymentActionRequest(null, false),
            key + "auth-2002");
        UUID refunded = captured(globex, "PAY-DEMO-2003", 320_000, key);
        paymentService.refund(refunded, new PaymentActionRequest(null, false),
            key + "refund-2003");

        captured(innotech, "PAY-DEMO-3001", 99_900, key);
        create(innotech, "PAY-DEMO-3002", 15_000, key);

        // Settlement period ends today in Asia/Kolkata, so the cutoff
        // (period-end 23:59:59 IST) is still ahead of the captures
        // just made, whatever the visitor's timezone.
        LocalDate todayIst = LocalDate.now(clock.withZone(ZoneId.of("Asia/Kolkata")));
        settlementService.createSettlement(new CreateSettlementRequest(
            acme, todayIst.minusDays(7), todayIst, null), key + "settlement-acme");

        // Statement: five exact matches, one amount mismatch (1 paise
        // short) and one reference with no internal payment — two
        // open exceptions for the visitor to work through.
        LocalDate valueDate = LocalDate.now(clock);
        String csv = "statement_ref,payment_ref,amount_paise,currency,value_date\n"
            + "STMT-DEMO-1,PAY-DEMO-1001,125000,INR," + valueDate + "\n"
            + "STMT-DEMO-2,PAY-DEMO-1002,49900,INR," + valueDate + "\n"
            + "STMT-DEMO-3,PAY-DEMO-1003,250000,INR," + valueDate + "\n"
            + "STMT-DEMO-4,PAY-DEMO-2001,75000,INR," + valueDate + "\n"
            + "STMT-DEMO-5,PAY-DEMO-2003,320000,INR," + valueDate + "\n"
            + "STMT-DEMO-6,PAY-DEMO-3001,99899,INR," + valueDate + "\n"
            + "STMT-DEMO-7,PAY-DEMO-9999,7000,INR," + valueDate + "\n";
        reconciliationService.importStatement(
            csv.getBytes(StandardCharsets.UTF_8), "demo-statement.csv", "demo-sandbox");
    }

    private UUID create(UUID merchantId, String ref, long amountPaise, String keyPrefix) {
        return paymentService.createPayment(new CreatePaymentRequest(
            merchantId, ref, amountPaise, "INR"), keyPrefix + "create-" + ref).body().id();
    }

    private UUID captured(UUID merchantId, String ref, long amountPaise, String keyPrefix) {
        UUID id = create(merchantId, ref, amountPaise, keyPrefix);
        paymentService.authorize(id, new PaymentActionRequest(null, false),
            keyPrefix + "auth-" + ref);
        paymentService.capture(id, new PaymentActionRequest(null, false),
            keyPrefix + "capture-" + ref);
        return id;
    }

    private static String randomSuffix() {
        SecureRandom random = new SecureRandom();
        StringBuilder sb = new StringBuilder(12);
        for (int i = 0; i < 12; i++) {
            sb.append(SUFFIX_ALPHABET[random.nextInt(SUFFIX_ALPHABET.length)]);
        }
        return sb.toString();
    }
}
