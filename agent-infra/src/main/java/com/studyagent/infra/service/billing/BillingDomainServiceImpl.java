package com.studyagent.infra.service.billing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.google.gson.Gson;
import com.stripe.Stripe;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.StripeException;
import com.stripe.model.Customer;
import com.stripe.model.Charge;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceCollection;
import com.stripe.model.InvoiceItem;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Product;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionItem;
import com.stripe.model.SubscriptionSchedule;
import com.stripe.model.checkout.Session;
import com.stripe.model.testhelpers.TestClock;
import com.stripe.net.RequestOptions;
import com.stripe.param.CustomerCreateParams;
import com.stripe.param.CustomerUpdateParams;
import com.stripe.param.InvoiceCreateParams;
import com.stripe.param.InvoiceItemCreateParams;
import com.stripe.param.InvoiceListParams;
import com.stripe.param.CouponCreateParams;
import com.stripe.param.SubscriptionScheduleCreateParams;
import com.stripe.param.SubscriptionScheduleReleaseParams;
import com.stripe.param.SubscriptionScheduleUpdateParams;
import com.stripe.param.SubscriptionUpdateParams;
import com.stripe.param.checkout.SessionCreateParams;
import com.studyagent.service.domain.billing.BasicTrialAccount;
import com.studyagent.service.domain.billing.PaymentRecoveryAccess;
import com.studyagent.service.domain.billing.PaymentRecoverySummary;
import com.studyagent.service.domain.billing.RecoveryReplacementCheckoutCommand;
import com.studyagent.service.domain.billing.IntroTrialPlans;
import com.studyagent.infra.entity.AddonPackageDefEntity;
import com.studyagent.infra.entity.RechargeOrderEntity;
import com.studyagent.infra.entity.StudyPassEntity;
import com.studyagent.infra.entity.StudyPassProductEntity;
import com.studyagent.infra.entity.SubscriptionPlanEntity;
import com.studyagent.infra.entity.UserSubscriptionEntity;
import com.studyagent.infra.mapper.AddonPackageDefMapper;
import com.studyagent.infra.mapper.RechargeOrderMapper;
import com.studyagent.infra.mapper.StudyPassMapper;
import com.studyagent.infra.mapper.StudyPassProductMapper;
import com.studyagent.infra.mapper.SubscriptionPaymentRecoveryMapper;
import com.studyagent.infra.mapper.SubscriptionPlanMapper;
import com.studyagent.infra.mapper.UserSubscriptionMapper;
import com.studyagent.service.domain.billing.BillingAddon;
import com.studyagent.service.domain.billing.BillingAccessState;
import com.studyagent.service.domain.billing.BillingCatalogResult;
import com.studyagent.service.domain.billing.BillingStudyPass;
import com.studyagent.service.domain.billing.StudyPassAccount;
import com.studyagent.service.domain.billing.BillingDomainException;
import com.studyagent.service.domain.billing.BillingDomainService;
import com.studyagent.service.domain.billing.BillingPricingContext;
import com.studyagent.service.domain.billing.BillingQuote;
import com.studyagent.service.domain.user.ClerkClient;
import com.studyagent.service.domain.billing.BillingHostedInvoiceResult;
import com.studyagent.service.domain.billing.BillingEntitlementPolicy;
import com.studyagent.service.domain.billing.BillingPlan;
import com.studyagent.service.domain.billing.BillingPortalSessionResult;
import com.studyagent.service.domain.billing.BillingRecordPageResult;
import com.studyagent.service.domain.billing.BillingRecordResult;
import com.studyagent.service.domain.billing.ConvertedYearlyTrialMigrationOutcome;
import com.studyagent.service.domain.billing.SubscriptionResult;
import com.studyagent.service.domain.payment.CheckoutSessionResult;
import com.studyagent.service.domain.quota.PlanQuotaService;
import com.studyagent.service.domain.quota.QuotaVipAccessService;
import com.studyagent.service.domain.user.UserRepository;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class BillingDomainServiceImpl implements BillingDomainService {
    @org.springframework.beans.factory.annotation.Autowired private SubscriptionContractMutationCoordinator contractMutations;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SubscriptionPaymentRecoveryMapper subscriptionPaymentRecoveryMapper;

    @org.springframework.beans.factory.annotation.Autowired
    private com.studyagent.infra.mapper.StripeWebhookEventMapper studyPaymentEvents;

    private static final Set<String> BLOCKING_SUBSCRIPTION_STATUSES = Set.of(
            "active", "trialing", "past_due", "unpaid", "incomplete", "paused"
    );
    private static final List<String> OPEN_CHECKOUT_STATES = List.of(
            "pending", "pending_checkout", "checkout_created");
    private static final List<String> MEMBERSHIP_PAYMENT_TYPES = List.of(
            "subscription_upgrade_manual", "subscription_upgrade", "subscription_replacement",
            "subscription_initial", IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL, IntroTrialPlans.ORDER_TYPE_PRO_TRIAL_ONCE);
    private static final List<String> UNSETTLED_PAYMENT_STATES = List.of(
            "paid", "switching", "switched", "switch_failed", "quota_failed", "review_required", "refund_pending");
    private static final Gson GSON = new Gson();
    private static final int DEFAULT_BILLING_RECORD_LIMIT = 50;
    private static final int MAX_BILLING_RECORD_LIMIT = 50;
    private static final DateTimeFormatter BILLING_RECORD_CURSOR_FORMATTER =
            DateTimeFormatter.ISO_LOCAL_DATE_TIME;
    private static final String BILLING_RECORD_EFFECTIVE_TIME_SQL =
            "COALESCE(paid_at, created_at, updated_at)";

    enum PlanChangeAction {
        NOOP,
        IMMEDIATE_UPGRADE,
        DEFERRED_CHANGE,
        UNSUPPORTED
    }

    private record BillingRecordCursor(LocalDateTime effectiveAt, Long id) {
    }

    private final SubscriptionPlanMapper subscriptionPlanMapper;
    private final AddonPackageDefMapper addonPackageDefMapper;
    private final StudyPassProductMapper studyPassProductMapper;
    private final StudyPassMapper studyPassMapper;
    private final UserSubscriptionMapper userSubscriptionMapper;
    private final RechargeOrderMapper rechargeOrderMapper;
    private final PlanQuotaService planQuotaService;
    private final UserRepository userRepository;
    private final QuotaVipAccessService quotaVipAccessService;
    private final UserSubscriptionBootstrapService userSubscriptionBootstrapService;
    private final BillingPricingService pricingService;
    private final ZonePricingSelectionService zonePricing;
    private final SubscriptionPriceRolloutService rolloutService;
    private final ClerkClient clerkClient;
    private ProTrialExperiment proTrialExperiment;

    @org.springframework.beans.factory.annotation.Autowired
    void setProTrialExperiment(ProTrialExperiment experiment) {
        this.proTrialExperiment = experiment;
    }

    private ProTrialExperiment.Assignment proTrialAssignment(String userId) {
        return proTrialExperiment == null ? null : proTrialExperiment.assignmentFor(userId);
    }

    private void assertProTrialAvailable(String userId, SubscriptionPlanEntity plan) {
        if (isIntroTrialPlan(plan)) {
            ProTrialExperiment.Assignment assignment = proTrialAssignment(userId);
            if (assignment != null && assignment.hideTrial()) {
                throw new BillingDomainException("INVALID_PLAN", "This trial offer is unavailable");
            }
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.studyagent.service.domain.billing.PaymentRecoveryAccessService paymentRecoveryAccessService;
    @org.springframework.beans.factory.annotation.Autowired
    private SubscriptionPaymentRecoveryService paymentRecoveryService;
    @org.springframework.beans.factory.annotation.Autowired
    private StripeBillingWebhookService subscriptionSync;
    @org.springframework.beans.factory.annotation.Autowired
    RenewalCancellationTasks renewalTasks;
    @org.springframework.beans.factory.annotation.Autowired
    private SubscriptionRecoveryStripeGateway recoveryStripeGateway;
    @org.springframework.beans.factory.annotation.Autowired
    private PaymentRecoveryProperties paymentRecoveryProperties;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;
    @org.springframework.beans.factory.annotation.Autowired
    private CheckoutCreationGuard checkoutGuard;



    @Value("${stripe.secret-key:}")
    private String stripeSecretKey;

    @Value("${payment.success-url:http://localhost:3000/payment-success}")
    private String successUrl;

    @Value("${payment.cancel-url:http://localhost:3000/payment-canceled}")
    private String cancelUrl;

    @Value("${billing.portal.mock-url:}")
    private String billingPortalMockUrl;

    @Value("${billing.portal.configuration-id:}")
    private String billingPortalConfigurationId;

    @Value("${billing.checkout.mock-enabled:false}")
    private boolean billingCheckoutMockEnabled;

    @Value("${billing.intro-trial.enabled:true}")
    private boolean introTrialEnabled;

    @Value("${billing.intro-trial.plan-code:" + IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY + "}")
    private String introTrialPlanCode;

    @Value("${billing.intro-trial.conversion-plan-code:"
            + IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_MONTHLY + "}")
    private String introTrialConversionPlanCode;

    /** When false, unpaid users cannot buy Basic without Trial. Default true: Basic is directly sellable. */
    @Value("${billing.intro-trial.allow-direct-purchase-basic:true}")
    private boolean allowDirectPurchaseBasic;

    @PostConstruct
    public void initializeStripe() {
        if (stripeSecretKey != null && !stripeSecretKey.isBlank()) {
            Stripe.apiKey = stripeSecretKey;
        }
    }

    @Override
    public BillingCatalogResult getCatalog() {
        String userId = BillingPricingContext.userId();
        ProTrialExperiment.Assignment experiment = proTrialAssignment(userId);
        String currency = currencyForMember(userId);
        // 会员目录按合同区/币种展示（展示价=账单价）；匿名/无合同按可信国家走区价。
        UserSubscriptionEntity current = hasText(userId) ? findByUser(userId) : null;
        UserSubscriptionEntity contractContext = current != null
                && BLOCKING_SUBSCRIPTION_STATUSES.contains(current.getStatus())
                && isRealStripeReference(current.getStripeSubscriptionId())
                ? current
                : null;
        List<BillingPlan> plans = subscriptionPlanMapper.selectList(
                        new LambdaQueryWrapper<SubscriptionPlanEntity>()
                                .eq(SubscriptionPlanEntity::getIsActive, true)
                                .orderByAsc(SubscriptionPlanEntity::getDisplayOrder))
                .stream()
                .filter(plan -> !isIntroTrialPlan(plan)
                        || (IntroTrialPlans.isSellableIntroTrialPlanCode(plan.getPlanCode())
                        && (experiment == null || !experiment.hideTrial())))
                .map(plan -> catalogPlan(plan, currency, contractContext))
                .filter(java.util.Objects::nonNull)
                .map(this::toPlan)
                .toList();
        List<BillingAddon> addons = addonPackageDefMapper.selectList(
                        new LambdaQueryWrapper<AddonPackageDefEntity>()
                                .eq(AddonPackageDefEntity::getIsActive, true)
                                .orderByAsc(AddonPackageDefEntity::getDisplayOrder))
                .stream()
                .map(addon -> catalogAddon(addon, currency, contractContext))
                .filter(java.util.Objects::nonNull)
                .map(this::toAddon)
                .toList();
        return BillingCatalogResult.builder()
                .experimentKey(experiment == null ? null : experiment.experimentKey())
                .experimentVariant(experiment == null ? null : experiment.variant())
                .regionalPricingEnabled(pricingService.isEnabled())
                .plans(plans)
                .addons(addons)
                .studyPass(findActiveStudyPassProduct())
                .build();
    }

    /**
     * 返回唯一启用的通行证目录项。没有启用行时返回 null——前端据此完全不展示通行证售卖入口，
     * 这是"Stripe Price 未就绪前不可售卖"的守门方式。
     */
    /** 不改动商品实体的数据库基准；返回仅用于本次报价/订单的副本。 */
    private SubscriptionPlanEntity pricedPlan(SubscriptionPlanEntity source, String currency, boolean newSale) {
        SubscriptionPlanEntity copy = new SubscriptionPlanEntity();
        org.springframework.beans.BeanUtils.copyProperties(source, copy);
        copy.setPriceCents(pricingService.amount(source.getStripePriceId(), currency, source.getPriceCents(),
                source.getCurrency(), isIntroTrialPlan(source) ? "week" : source.getBillingInterval(), newSale, source.getStripeProductId()));
        copy.setCurrency(currency);
        return copy;
    }

    private AddonPackageDefEntity pricedAddon(AddonPackageDefEntity source, String currency) {
        AddonPackageDefEntity copy = new AddonPackageDefEntity();
        org.springframework.beans.BeanUtils.copyProperties(source, copy);
        copy.setPriceCents(pricingService.amount(source.getStripePriceId(), currency, source.getPriceCents(), source.getCurrency(),
                null, true, source.getStripeProductId()));
        copy.setCurrency(currency);
        return copy;
    }

    private StudyPassProductEntity pricedProduct(StudyPassProductEntity source, String currency) {
        StudyPassProductEntity copy = new StudyPassProductEntity();
        org.springframework.beans.BeanUtils.copyProperties(source, copy);
        copy.setPriceCents(pricingService.amount(source.getStripePriceId(), currency, source.getPriceCents(), source.getCurrency(),
                "subscription".equals(source.getBillingType()) ? "month" : null, true, source.getStripeProductId()));
        copy.setCurrency(currency);
        return copy;
    }

    // ------------------------------------------------------------------
    // Zone pricing：Selection 驱动的实体副本（①新购 / ②会员合同 / ③Study Pass）
    // ------------------------------------------------------------------

    private SubscriptionPlanEntity applyPlanSelection(
            SubscriptionPlanEntity source, ZonePricingSelectionService.PricingSelection selection) {
        SubscriptionPlanEntity copy = new SubscriptionPlanEntity();
        org.springframework.beans.BeanUtils.copyProperties(source, copy);
        copy.setStripePriceId(selection.stripePriceId());
        if (hasText(selection.stripeProductId())) {
            copy.setStripeProductId(selection.stripeProductId());
        }
        copy.setPriceCents(selection.amountMinor());
        copy.setCurrency(selection.currency());
        // 试用价在 Stripe 是 week/1（7 天），但目录契约的 billingInterval 表示「转正周期」，
        // 前端 Pro Trial 卡片按 month 匹配；两者别混用，quote 侧仍显式用 week。
        if (selection.billingInterval() != null && !isIntroTrialPlan(copy)) {
            copy.setBillingInterval(selection.billingInterval());
        }
        return copy;
    }

    private AddonPackageDefEntity applyAddonSelection(
            AddonPackageDefEntity source, ZonePricingSelectionService.PricingSelection selection) {
        AddonPackageDefEntity copy = new AddonPackageDefEntity();
        org.springframework.beans.BeanUtils.copyProperties(source, copy);
        copy.setStripePriceId(selection.stripePriceId());
        if (hasText(selection.stripeProductId())) {
            copy.setStripeProductId(selection.stripeProductId());
        }
        copy.setPriceCents(selection.amountMinor());
        copy.setCurrency(selection.currency());
        return copy;
    }

    private StudyPassProductEntity applyStudyPassSelection(
            StudyPassProductEntity source, ZonePricingSelectionService.PricingSelection selection) {
        StudyPassProductEntity copy = new StudyPassProductEntity();
        org.springframework.beans.BeanUtils.copyProperties(source, copy);
        copy.setStripePriceId(selection.stripePriceId());
        if (hasText(selection.stripeProductId())) {
            copy.setStripeProductId(selection.stripeProductId());
        }
        copy.setPriceCents(selection.amountMinor());
        copy.setCurrency(selection.currency());
        return copy;
    }

    /** 路径①：独立新购（匿名目录 / 首购与试用结账）。 */
    private SubscriptionPlanEntity pricedPlanForSale(SubscriptionPlanEntity source, boolean newSale) {
        Optional<ZonePricingSelectionService.PricingSelection> selection = zonePricing.newPurchaseSelection(
                source.getPlanCode(), ZonePricingSelectionService.KIND_SUBSCRIPTION_PLAN);
        if (selection.isPresent()) {
            return applyPlanSelection(source, selection.get());
        }
        return pricedPlan(source, pricingService.newPurchaseCurrency(), newSale);
    }

    /** 路径②：会员合同动作，按合同三列解析；legacy 合同保持既有币种行为。 */
    private SubscriptionPlanEntity pricedPlanForContract(
            UserSubscriptionEntity contract, SubscriptionPlanEntity target, boolean activeRequired, String fallbackCurrency) {
        Optional<ZonePricingSelectionService.PricingSelection> selection = zonePricing.memberSelection(
                contract, target.getPlanCode(), ZonePricingSelectionService.KIND_SUBSCRIPTION_PLAN);
        if (selection.isPresent()) {
            return applyPlanSelection(target, selection.get());
        }
        return pricedPlan(target, fallbackCurrency, activeRequired);
    }

    private AddonPackageDefEntity pricedAddonForContract(
            UserSubscriptionEntity contract, AddonPackageDefEntity source, String fallbackCurrency) {
        Optional<ZonePricingSelectionService.PricingSelection> selection = zonePricing.memberSelection(
                contract, source.getAddonCode(), ZonePricingSelectionService.KIND_ADDON);
        if (selection.isPresent()) {
            return applyAddonSelection(source, selection.get());
        }
        return pricedAddon(source, fallbackCurrency);
    }

    private AddonPackageDefEntity pricedAddonForSale(AddonPackageDefEntity source, String fallbackCurrency) {
        Optional<ZonePricingSelectionService.PricingSelection> selection = zonePricing.newPurchaseSelection(
                source.getAddonCode(), ZonePricingSelectionService.KIND_ADDON);
        if (selection.isPresent()) {
            return applyAddonSelection(source, selection.get());
        }
        return pricedAddon(source, fallbackCurrency);
    }

    /** 路径③：Study Pass 新购走①；已有 Pass 的解析在 webhook 侧按自身 Price 反查。 */
    private StudyPassProductEntity pricedStudyPassForSale(StudyPassProductEntity source, String fallbackCurrency) {
        Optional<ZonePricingSelectionService.PricingSelection> selection = zonePricing.newPurchaseSelection(
                source.getPassCode(), ZonePricingSelectionService.KIND_STUDY_PASS);
        if (selection.isPresent()) {
            return applyStudyPassSelection(source, selection.get());
        }
        return pricedProduct(source, fallbackCurrency);
    }

    /** Stripe 元数据：购买国家 + 绑定区/版本/SKU（试用加转正价）。legacy 只带国家。 */
    private Map<String, String> zoneMetadata(String stripePriceId) {
        Map<String, String> metadata = new LinkedHashMap<>();
        String country = purchaseCountry();
        if (country != null) {
            metadata.put("pricing_country", country);
        }
        Optional<ZonePricingSelectionService.RegistryBinding> binding =
                zonePricing.registryBinding(stripePriceId);
        if (binding.isEmpty()) {
            return metadata;
        }
        ZonePricingSelectionService.RegistryBinding registry = binding.get();
        metadata.put("pricing_zone", registry.zoneCode());
        metadata.put("pricing_version", registry.priceVersion());
        metadata.put("sku_code", registry.skuCode());
        if (registry.renewalPriceId() != null) {
            metadata.put("renewal_price_id", registry.renewalPriceId());
        }
        return metadata;
    }

    /** 请求作用域的可信国家（过滤层已校验 ISO）；无头/未知返回 null。 */
    private static String purchaseCountry() {
        String country = BillingPricingContext.country();
        return country == null || country.isBlank() ? null : country.trim().toUpperCase(Locale.ROOT);
    }

    private static void putAllMetadata(
            SessionCreateParams.Builder builder, Map<String, String> metadata) {
        for (Map.Entry<String, String> entry : metadata.entrySet()) {
            builder.putMetadata(entry.getKey(), entry.getValue());
        }
    }

    /** 指纹 context：zone 绑定加 区/版本/当前价；legacy 保持原拼接形态。 */
    private String zoneQuoteContext(String stripePriceId, String legacyContext) {
        Optional<ZonePricingSelectionService.RegistryBinding> binding =
                zonePricing.registryBinding(stripePriceId);
        if (binding.isEmpty()) {
            return legacyContext;
        }
        return "zone=" + binding.get().zoneCode()
                + ";version=" + binding.get().priceVersion()
                + ";price=" + stripePriceId
                + ";legacy=" + legacyContext;
    }

    private SubscriptionPlanEntity catalogPlan(
            SubscriptionPlanEntity source, String currency, UserSubscriptionEntity contractContext) {
        try {
            SubscriptionPlanEntity plan = contractContext != null
                    ? pricedPlanForContract(contractContext, source, true, currency)
                    : pricedPlanForSale(source, true);
            // zone 试用的转正绑定已在 Selection 构建时校验；legacy 试用沿用转正目标探针。
            if (isIntroTrialPlan(plan)
                    && zonePricing.registryBinding(plan.getStripePriceId()).isEmpty()
                    && (pricingService.isEnabled()
                        || !plan.getCurrency().equals(source.getCurrency() == null ? "usd" : source.getCurrency()))) {
                pricedPlan(requirePlan(resolveConversionPlanCode(plan), true), plan.getCurrency(), true);
            }
            return plan;
        } catch (BillingDomainException e) {
            if (!"PRICING_CURRENCY_UNAVAILABLE".equals(e.getCode())) throw e;
            log.warn("SKU unavailable for currency: sku={}, currency={}", source.getPlanCode(), currency);
            return null;
        }
    }

    private AddonPackageDefEntity catalogAddon(
            AddonPackageDefEntity source, String currency, UserSubscriptionEntity contractContext) {
        try {
            return contractContext != null
                    ? pricedAddonForContract(contractContext, source, currency)
                    : pricedAddonForSale(source, currency);
        }
        catch (BillingDomainException e) {
            if (!"PRICING_CURRENCY_UNAVAILABLE".equals(e.getCode())) throw e;
            return null;
        }
    }

    private String currencyForMember(String userId) {
        UserSubscriptionEntity current = hasText(userId) ? findByUser(userId) : null;
        if (current != null && (BLOCKING_SUBSCRIPTION_STATUSES.contains(current.getStatus()) || recoveryAccess(current).paidCycleValid())
                && isRealStripeReference(current.getStripeSubscriptionId())) {
            // 合同币种列（webhook 回填）：免一次 Stripe retrieve，也是 zone 合同的真值。
            if (hasText(current.getCurrency())) {
                return current.getCurrency();
            }
            try { return BillingPricingService.subscriptionCurrency(retrieveStripeSubscription(current.getStripeSubscriptionId())); }
            catch (StripeException e) {
                // 合同 ID 可能已被删除/迁移；不能因为读币种失败把整个定价页打成 500。
                if (isMissingStripeSubscription(e)) {
                    log.warn("Stale Stripe subscription {}, fallback to new purchase currency: {}",
                            current.getStripeSubscriptionId(), e.getMessage());
                    return pricingService.newPurchaseCurrency();
                }
                throw stripeFailure("Read subscription currency failed", e);
            }
        }
        if (current != null && "pro_trial_once".equals(current.getPlanCode()) && !isExpiredOneTimeProTrial(current)) {
            RechargeOrderEntity paid = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getClerkUserId, userId).eq(RechargeOrderEntity::getPlanCode, current.getPlanCode())
                    .in(RechargeOrderEntity::getStatus, List.of("paid", "completed")).orderByDesc(RechargeOrderEntity::getId).last("LIMIT 1"));
            if (paid == null || !hasText(paid.getCurrency())) throw BillingPricingService.unavailable("Historical trial currency is unavailable");
            return paid.getCurrency();
        }
        return pricingService.newPurchaseCurrency();
    }

    private BillingQuote simpleQuote(String user, String kind, String sku, String currency, int amount,
                                    String interval, Integer days, Integer renewal, String context) {
        return pricingService.quote(user, kind, sku, "purchase", currency, amount, interval, days, renewal, context, null);
    }

    private BillingQuote initialPurchaseQuote(String user, SubscriptionPlanEntity plan) {
        // zone 试用：转正价来自同区同版本 renewal 绑定（Selection 构建时已校验金额）。
        Optional<ZonePricingSelectionService.PricingSelection> zoneTrial =
                zonePricing.selectionByPriceId(plan.getStripePriceId(), plan.getCurrency());
        String renewalPriceId;
        Integer renewalAmount;
        if (zoneTrial.isPresent()) {
            renewalPriceId = zoneTrial.get().renewalPriceId() != null
                    ? zoneTrial.get().renewalPriceId()
                    : plan.getStripePriceId();
            renewalAmount = zoneTrial.get().renewalAmountMinor() != null
                    ? zoneTrial.get().renewalAmountMinor()
                    : plan.getPriceCents();
        } else if (isIntroTrialPlan(plan)) {
            SubscriptionPlanEntity renewal = pricedPlan(requirePlan(resolveConversionPlanCode(plan)), plan.getCurrency(), true);
            renewalPriceId = renewal.getStripePriceId();
            renewalAmount = renewal.getPriceCents();
        } else {
            renewalPriceId = plan.getStripePriceId();
            renewalAmount = plan.getPriceCents();
        }
        return simpleQuote(user, "subscription", plan.getPlanCode(), plan.getCurrency(), plan.getPriceCents(),
                isIntroTrialPlan(plan) ? "week" : plan.getBillingInterval(), plan.getTrialDays(), renewalAmount,
                zoneQuoteContext(plan.getStripePriceId(),
                        plan.getStripePriceId() + ":" + renewalPriceId));
    }

    private void confirmInitialPurchase(String user, SubscriptionPlanEntity plan) {
        if (pricingService.isEnabled() || BillingPricingContext.confirmation() != null) pricingService.assertConfirmed(initialPurchaseQuote(user, plan));
    }

    private BillingQuote upgradePurchaseQuote(String user, SubscriptionPlanEntity target, UserSubscriptionEntity current, UpgradeChargeQuote quote) {
        String upgradeContext = current.getStripeSubscriptionId() + ":" + target.getStripePriceId()
                + ":" + current.getCurrentPeriodEnd()
                + ":" + quote.getSnapshotVersion()
                + ":" + Objects.toString(quote.getSourceType(), "")
                + ":" + Objects.toString(quote.getSourceInvoiceId(), "")
                + ":" + Objects.toString(quote.getSourceOrderNo(), "")
                + ":" + Objects.toString(quote.getSourcePaymentIntentId(), "")
                + ":" + quote.getCurrentNetPaidCents()
                + ":" + quote.getCarriedCreditCents()
                + ":" + quote.getRemainingAnnualMonthsExcludingCurrent()
                + ":" + quote.getCreditCents();
        return pricingService.quote(user, "subscription", target.getPlanCode(), "upgrade", target.getCurrency(), quote.getAmountCents(),
                target.getBillingInterval(), null, target.getPriceCents(),
                zoneQuoteContext(target.getStripePriceId(), upgradeContext), null);
    }

    private BillingQuote deferredPurchaseQuote(String user, SubscriptionPlanEntity target, UserSubscriptionEntity current) {
        return pricingService.quote(user, "subscription", target.getPlanCode(), "downgrade", target.getCurrency(), 0,
                target.getBillingInterval(), null, target.getPriceCents(),
                zoneQuoteContext(target.getStripePriceId(),
                        current.getStripeSubscriptionId() + ":" + target.getStripePriceId()),
                current.getCurrentPeriodEnd());
    }

    private long recoveryId(String value) {
        try {
            long id = Long.parseLong(value);
            if (id > 0) return id;
        } catch (NumberFormatException ignored) { }
        throw new BillingDomainException("BILLING_RECORD_NOT_FOUND", "Recovery record not found");
    }

    private SubscriptionPlanEntity recoveryReplacementPlan(String target) {
        SubscriptionPlanEntity plan = requirePlan(target, false);
        if (isIntroTrialPlan(plan) || isOneTimeProTrialPlan(plan) || "free".equals(plan.getTier())
                || (plan.getTrialDays() != null && plan.getTrialDays() > 0)
                || !("month".equals(plan.getBillingInterval()) || "year".equals(plan.getBillingInterval()))) {
            throw new BillingDomainException("PRICING_NOT_ELIGIBLE", "Choose a current formal subscription plan");
        }
        return plan;
    }

    private SubscriptionPlanEntity priceReplacement(SubscriptionPlanEntity plan, UserSubscriptionEntity current,
                                                      PaymentRecoverySummary summary) {
        String currency = summary == null ? null : summary.currency();
        if (currency == null || !currency.matches("[a-zA-Z]{3}")
                || (hasText(current.getCurrency()) && !currency.equalsIgnoreCase(current.getCurrency())))
            throw BillingPricingService.unavailable("Cannot verify the original subscription currency");
        // Reuse the existing contract price registry. Legacy contracts also require a live price lookup,
        // even when new-purchase regional pricing is disabled.
        SubscriptionPlanEntity selected = zonePricing.memberSelection(current, plan.getPlanCode(),
                        ZonePricingSelectionService.KIND_SUBSCRIPTION_PLAN)
                .map(selection -> applyPlanSelection(plan, selection))
                .orElseGet(() -> {
                    if (!hasText(plan.getStripePriceId()))
                        throw BillingPricingService.unavailable("Missing replacement price");
                    SubscriptionPlanEntity copy = new SubscriptionPlanEntity();
                    org.springframework.beans.BeanUtils.copyProperties(plan, copy);
                    copy.setCurrency(currency.toLowerCase(java.util.Locale.ROOT));
                    copy.setPriceCents(pricingService.amount(plan.getStripePriceId(), copy.getCurrency(), null, null,
                            plan.getBillingInterval(), true, plan.getStripeProductId()));
                    return copy;
                });
        if (!currency.equalsIgnoreCase(selected.getCurrency()) || selected.getPriceCents() == null || selected.getPriceCents() <= 0)
            throw BillingPricingService.unavailable("Replacement price unavailable in subscription currency");
        if (!hasText(selected.getStripePriceId()))
            throw new BillingDomainException("PLAN_PRICE_NOT_CONFIGURED", "Stripe Price is not configured for the formal target");
        return selected;
    }

    private BillingQuote recoveryReplacementQuote(String user, long id, SubscriptionPlanEntity plan, UserSubscriptionEntity current) {
        return simpleQuote(user, "subscription_replacement", plan.getPlanCode(), plan.getCurrency(), plan.getPriceCents(),
                plan.getBillingInterval(), null, plan.getPriceCents(),
                zoneQuoteContext(plan.getStripePriceId(), "recovery:" + id + ":" + current.getStripeSubscriptionId() + ":" + plan.getStripePriceId()));
    }

    @Override
    public BillingQuote getRecoveryReplacementQuote(String user, String recovery, String target) {
        long id = recoveryId(recovery);
        SubscriptionPlanEntity plan = recoveryReplacementPlan(target);
        paymentRecoveryService.assertReplacementEligible(user, id);
        UserSubscriptionEntity current = findByUser(user);
        if (current == null) throw new BillingDomainException("BILLING_RECORD_NOT_FOUND", "Recovery record not found");
        return recoveryReplacementQuote(user, id, priceReplacement(plan, current, paymentRecoveryService.summary(user,id)), current);
    }

    @Override
    public CheckoutSessionResult createRecoveryReplacementCheckout(String user, String email, RecoveryReplacementCheckoutCommand command) {
        try (BillingPricingContext ignored = BillingPricingContext.open(BillingPricingContext.country())) {
            BillingPricingContext.confirm(command.expectedCurrency(), command.expectedAmountCents(), command.quoteVersion());
            return createRecoveryReplacementCheckoutConfirmed(user, command);
        }
    }

    private CheckoutSessionResult createRecoveryReplacementCheckoutConfirmed(String user, RecoveryReplacementCheckoutCommand command) {
        requireStripeConfigured();
        long id = recoveryId(command.recoveryId());
        SubscriptionPlanEntity plan = recoveryReplacementPlan(command.targetPlanCode());
        paymentRecoveryService.assertReplacementEligible(user, id);
        UserSubscriptionEntity current = findByUser(user);
        if (current == null || !hasText(current.getStripeCustomerId()))
            throw new BillingDomainException("STRIPE_CUSTOMER_NOT_FOUND", "Recovery billing customer is unavailable");
        PaymentRecoverySummary summary = paymentRecoveryService.summary(user, id);
        plan = priceReplacement(plan, current, summary);
        BillingQuote quote = recoveryReplacementQuote(user, id, plan, current);
        if (!hasText(command.quoteVersion()) || !hasText(command.expectedCurrency()) || command.expectedAmountCents() == null)
            throw new com.studyagent.service.domain.billing.BillingPricingException("PRICING_QUOTE_REQUIRED", quote);
        pricingService.assertConfirmed(quote);
        var active = paymentRecoveryService.activeReplacement(user, id);
        if (active != null) {
            if (!plan.getPlanCode().equals(active.getTargetPlanCode()) || !"OPEN".equals(active.getState())
                    || !hasText(active.getCheckoutSessionId()))
                throw new BillingDomainException("PAYMENT_PROCESSING", "The existing replacement checkout must be verified first");
            RechargeOrderEntity order = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getOrderNo, active.getOrderNo())
                    .eq(RechargeOrderEntity::getClerkUserId, user).last("LIMIT 1"));
            return recoveryCheckoutResult(user, id, current, plan, active, order, command.resumeToken());
        }
        Instant expires = Instant.now().plusSeconds(31 * 60);
        if (summary.deadlineAt() == null) throw new BillingDomainException("PAYMENT_PROCESSING", "Recovery deadline is being verified");
        Instant deadline = summary.deadlineAt().atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant();
        if (expires.isAfter(deadline)) expires = deadline;
        if (expires.isBefore(Instant.now().plusSeconds(1800)))
            throw new BillingDomainException("PAYMENT_PROCESSING", "Not enough recovery time remains for checkout");
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setOrderNo(generateOrderNo()); order.setOrderType("subscription_replacement"); order.setClerkUserId(user);
        order.setFeatureCode("subscription"); order.setPackageCode(plan.getPlanCode()); order.setPlanCode(plan.getPlanCode());
        order.setTargetPlanCode(plan.getPlanCode()); order.setQuotaAmount(0L); order.setPriceCents(plan.getPriceCents());
        order.setQuotedAmountCents(plan.getPriceCents()); order.setCurrency(plan.getCurrency()); order.setStatus("pending");
        order.setCreatedAt(LocalDateTime.now()); order.setUpdatedAt(order.getCreatedAt());
        order.setBizContext(GSON.toJson(Map.of("recovery_id", id, "old_subscription_id", current.getStripeSubscriptionId(),
                "stripe_price_id", plan.getStripePriceId(), "quote_version", quote.getQuoteVersion())));
        Map<String, String> metadata = Map.of("purchase_type", "subscription_replacement", "recovery_id", String.valueOf(id),
                "old_subscription_id", current.getStripeSubscriptionId(), "order_no", order.getOrderNo(), "clerk_user_id", user,
                "plan_code", plan.getPlanCode());
        var subscriptionData = SessionCreateParams.SubscriptionData.builder().putAllMetadata(metadata).build();
        SessionCreateParams params = buildSubscriptionCheckoutParams(user, current.getStripeCustomerId(), plan.getPlanCode(), plan,
                resolveCheckoutSuccessUrl(command.successUrl(), command.resumeToken()), resolveCheckoutCancelUrl(command.cancelUrl()),
                subscriptionData, "subscription_replacement", null, metadata, expires.getEpochSecond());
        var reservation = paymentRecoveryService.reserveReplacement(user, id, order, params, expires);
        paymentRecoveryService.runDueAction(reservation.actionId());
        var saved = paymentRecoveryService.replacement(user, reservation.orderNo());
        if (saved != null && "CANCELED".equals(saved.getState()) && !hasText(saved.getCheckoutSessionId()))
            throw new BillingDomainException("STRIPE_ERROR", "Checkout was not created. Refresh your subscription before trying again.");
        return recoveryCheckoutResult(user, id, current, plan, saved, order, command.resumeToken());
    }

    private CheckoutSessionResult recoveryCheckoutResult(String user, long id, UserSubscriptionEntity current,
            SubscriptionPlanEntity plan,
            com.studyagent.infra.entity.SubscriptionRecoveryReplacementEntity replacement, RechargeOrderEntity order, String resumeToken) {
        if (replacement == null || !"OPEN".equals(replacement.getState()) || !hasText(replacement.getCheckoutSessionId()))
            throw new BillingDomainException("PAYMENT_PROCESSING", "Checkout creation is being verified");
        Session session = recoveryStripeGateway.readCheckout(replacement.getCheckoutSessionId());
        Map<String, String> metadata = session == null ? null : session.getMetadata();
        if (session == null || !"open".equals(session.getStatus()) || !"unpaid".equals(session.getPaymentStatus())
                || metadata == null || !"subscription_replacement".equals(metadata.get("purchase_type"))
                || !String.valueOf(id).equals(metadata.get("recovery_id")) || !user.equals(metadata.get("clerk_user_id"))
                || !replacement.getOrderNo().equals(metadata.get("order_no"))
                || !current.getStripeSubscriptionId().equals(metadata.get("old_subscription_id"))
                || !current.getStripeCustomerId().equals(session.getCustomer())
                || session.getExpiresAt() == null || session.getExpiresAt() <= Instant.now().getEpochSecond() || !hasText(session.getUrl()))
            throw new BillingDomainException("PAYMENT_PROCESSING", "Checkout status must be verified");
        // The request already confirmed the current price. Reconfirming it cannot
        // change an existing Checkout. Keep its reservation until an explicit exit.
        if (order == null || !"subscription_replacement".equals(order.getOrderType())
                || !replacement.getOrderNo().equals(order.getOrderNo())
                || !replacement.getCheckoutSessionId().equals(session.getId())
                || (hasText(order.getStripeSessionId()) && !session.getId().equals(order.getStripeSessionId()))
                || !plan.getPlanCode().equals(metadata.get("plan_code"))
                || !plan.getPlanCode().equals(order.getTargetPlanCode())
                || !matchesCheckoutSnapshot(session, order, plan.getPriceCents(), plan.getCurrency(), plan.getStripePriceId()))
            throw new BillingDomainException("PAYMENT_PROCESSING", "Refresh the existing replacement checkout");
        try {
            paymentRecoveryService.assertReplacementEligible(user, id);
        } catch (BillingDomainException noLongerEligible) {
            paymentRecoveryService.requestReplacementExit(user, id, replacement.getOrderNo());
            throw new BillingDomainException("PAYMENT_PROCESSING", "Refresh the current payment status");
        }
        return CheckoutSessionResult.builder().orderNo(replacement.getOrderNo()).checkoutKind("session")
                .sessionId(session.getId()).referenceId(session.getId()).checkoutUrl(session.getUrl()).expiresAt(session.getExpiresAt())
                .resumeToken(resumeToken).quotedAmountCents(order.getPriceCents()).targetPlanCode(plan.getPlanCode()).build();
    }

    @Override
    public BillingHostedInvoiceResult createRecoveryHostedInvoice(String user, String recovery) {
        return paymentRecoveryService.createHostedInvoice(user, recoveryId(recovery));
    }

    @Override
    public PaymentRecoverySummary getRecoveryByPublicReference(String user, String reference) {
        return paymentRecoveryService.summaryByPublicReference(user, reference);
    }

    @Override
    public PaymentRecoverySummary reconcilePaymentRecovery(String user, String recovery) {
        long id = recoveryId(recovery);
        paymentRecoveryService.summary(user, id); // Validate ownership before any reconciliation intent.
        paymentRecoveryService.requestReconcile(id);
        paymentRecoveryService.reconcile(id);
        return paymentRecoveryService.summary(user, id);
    }

    @Override
    public PaymentRecoverySummary exitRecoveryReplacement(String user, String recovery, String orderNo) {
        long id = recoveryId(recovery);
        paymentRecoveryService.requestReplacementExit(user, id, orderNo);
        return paymentRecoveryService.summary(user, id);
    }

    @Override
    public BillingQuote getPurchaseQuote(String user, String kind, String sku) {
        if (!hasText(user)) throw new BillingDomainException("PRICING_NOT_ELIGIBLE", "Login is required");
        if ("subscription".equals(kind)) {
            SubscriptionPlanEntity plan = requirePlan(sku);
            assertSellableIntroTrialPlan(plan);
            assertProTrialAvailable(user, plan);
            UserSubscriptionEntity current = findByUser(user);
            assertRecoveryMutationAllowed(current);
            assertCurrentSubscriptionCannotBuyIntroTrial(current, plan);
            if (current != null && BLOCKING_SUBSCRIPTION_STATUSES.contains(current.getStatus())
                    && isRealStripeReference(current.getStripeSubscriptionId())) {
                if (BillingEntitlementPolicy.requiresPaymentResolution(current.getStatus())) {
                    if (isIncompleteSubscription(current)) {
                        SubscriptionPlanEntity pricedPlan = pricedPlanForSale(plan, true);
                        if (reusableInitialCheckoutForIncomplete(user, pricedPlan, null, InitialCheckoutMode.QUOTE) != null) {
                            return initialPurchaseQuote(user, pricedPlan);
                        }
                    }
                    throw new BillingDomainException("PRICING_NOT_ELIGIBLE", "Resolve the current payment first");
                }
                String currency = currencyForMember(user);
                SubscriptionPlanEntity source = pricedPlanForContract(current, requireCurrentPlan(current), false, currency);
                plan = pricedPlanForContract(current, plan, true, currency);
                PlanChangeAction action = classifyPlanChange(source.getPlanCode(), source.getTier(), source.getBillingInterval(),
                        plan.getPlanCode(), plan.getTier(), plan.getBillingInterval());
                if (action == PlanChangeAction.DEFERRED_CHANGE) return deferredPurchaseQuote(user, plan, current);
                if (action != PlanChangeAction.IMMEDIATE_UPGRADE)
                    throw new BillingDomainException("PRICING_NOT_ELIGIBLE", "This plan is not a purchasable change");
                assertMembershipPaymentSettled(rechargeOrderMapper, user, false);
                UpgradeChargeQuote charge = manualUpgradeQuote(user, source, plan, current);
                return upgradePurchaseQuote(user, plan, current, charge);
            }
            if (isIntroTrialPlan(plan) && current != null) assertIntroTrialEligible(current, current.getStripeCustomerId());
            return initialPurchaseQuote(user, pricedPlanForSale(plan, true));
        }
        if ("addon".equals(kind)) {
            assertRecoveryFeatureAllowed(findByUser(user), "addon_purchase");
            if (!isPaidMember(user)) throw new BillingDomainException("PRICING_NOT_ELIGIBLE", "A paid membership is required");
            AddonPackageDefEntity addon = pricedAddonForContract(findByUser(user), requireAddon(sku), currencyForMember(user));
            return simpleQuote(user, kind, addon.getAddonCode(), addon.getCurrency(), addon.getPriceCents(), null, null, null,
                    zoneQuoteContext(addon.getStripePriceId(), addon.getStripePriceId()));
        }
        if ("study_pass".equals(kind)) {
            if (hasStudyMembership(findByUser(user)) || findActiveStudyPass(user, LocalDateTime.now()) != null)
                throw new BillingDomainException("PRICING_NOT_ELIGIBLE", "Study access is already included");
            StudyPassEntity latestPass = findLatestStudyPass(user, false);
            if (latestPass != null && hasText(latestPass.getStripeSubscriptionId())
                    && !List.of("canceled", "superseded", "refunded").contains(latestPass.getStatus()))
                throw new BillingDomainException("PRICING_NOT_ELIGIBLE", "Manage the existing Study Pass subscription first");
            StudyPassProductEntity pass = pricedStudyPassForSale(requireStudyPassProduct(sku), pricingService.newPurchaseCurrency());
            boolean recurring = "subscription".equals(pass.getBillingType());
            return simpleQuote(user, kind, pass.getPassCode(), pass.getCurrency(), pass.getPriceCents(), recurring ? "month" : null,
                    null, recurring ? pass.getPriceCents() : null,
                    zoneQuoteContext(pass.getStripePriceId(), pass.getStripePriceId()));
        }
        throw new BillingDomainException("PRICING_NOT_ELIGIBLE", "Unsupported purchase kind");
    }

    private boolean matchesCheckoutSnapshot(Session session, RechargeOrderEntity order, int amount, String currency, String priceId) {
        if (session == null || !java.util.Objects.equals(order.getClerkUserId(), session.getClientReferenceId())
                || !java.util.Objects.equals(currency, session.getCurrency())
                || !java.util.Objects.equals(currency, order.getCurrency())
                || !java.util.Objects.equals(amount, order.getPriceCents())) return false;
        Long subtotal = session.getAmountSubtotal() != null ? session.getAmountSubtotal() : session.getAmountTotal();
        if (!java.util.Objects.equals((long) amount, subtotal) || session.getLineItems() == null
                || session.getLineItems().getData() == null || session.getLineItems().getData().size() != 1) return false;
        var item = session.getLineItems().getData().get(0);
        return Long.valueOf(1).equals(item.getQuantity()) && item.getPrice() != null && priceId.equals(item.getPrice().getId());
    }

    private BillingStudyPass findActiveStudyPassProduct() {
        List<StudyPassProductEntity> products = studyPassProductMapper.selectList(
                new LambdaQueryWrapper<StudyPassProductEntity>()
                        .eq(StudyPassProductEntity::getIsActive, true)
                        .orderByAsc(StudyPassProductEntity::getDisplayOrder));
        if (products.isEmpty()) {
            return null;
        }
        StudyPassProductEntity product = products.get(0);
        try {
            // 目录与下单同源：区价（含默认区）优先；无区选价时才回退 legacy 目录价。
            product = pricedStudyPassForSale(product, pricingService.newPurchaseCurrency());
        } catch (BillingDomainException e) {
            if (!"PRICING_CURRENCY_UNAVAILABLE".equals(e.getCode())) throw e;
            return null;
        }
        return BillingStudyPass.builder()
                .billingType("subscription".equals(product.getBillingType()) ? "subscription" : "one_time")
                .passCode(product.getPassCode())
                .stripeProductId(product.getStripeProductId())
                .stripePriceId(product.getStripePriceId())
                .priceCents(product.getPriceCents())
                .currency(product.getCurrency())
                .validityDays(product.getValidityDays())
                .billingInterval("subscription".equals(product.getBillingType()) ? "month" : null)
                .build();
    }

    // The user row serializes purchases, including when the order range is empty.
    // Avoid next-key locks on other buyers' insert positions while calling Stripe.
    @Override
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public CheckoutSessionResult createSubscriptionCheckout(
            String clerkUserId,
            String customerEmail,
            String planCode,
            String requestedSuccessUrl,
            String requestedCancelUrl,
            String resumeToken) {
        userSubscriptionBootstrapService.ensureExists(clerkUserId);
        return createSubscriptionCheckoutLocked(
                clerkUserId,
                customerEmail,
                planCode,
                requestedSuccessUrl,
                requestedCancelUrl,
                resumeToken);
    }

    private CheckoutSessionResult createSubscriptionCheckoutLocked(
            String clerkUserId,
            String customerEmail,
            String planCode,
            String requestedSuccessUrl,
            String requestedCancelUrl,
            String resumeToken) {
        boolean mockCheckout = shouldUseMockCheckout();
        if (!mockCheckout) {
            requireStripeConfigured();
        }
        SubscriptionPlanEntity plan = requirePlan(planCode, !mockCheckout);
        planCode = plan.getPlanCode();
        assertSellableIntroTrialPlan(plan);
        assertProTrialAvailable(clerkUserId, plan);
        UserSubscriptionEntity userSubscription = getOrCreateUserSubscription(clerkUserId);
        assertRecoveryMutationAllowed(userSubscription);
        assertCurrentSubscriptionCannotBuyIntroTrial(userSubscription, plan);
        if (mockCheckout) {
            plan = pricedPlanForSale(plan, true);
            confirmInitialPurchase(clerkUserId, plan);
            return createMockSubscriptionCheckout(
                    clerkUserId,
                    plan,
                    userSubscription,
                    requestedSuccessUrl,
                    resumeToken);
        }
        UserSubscriptionEntity lockedSubscription = userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        if (lockedSubscription == null) throw initialPaymentPending();
        userSubscription = lockedSubscription;
        assertCurrentSubscriptionCannotBuyIntroTrial(userSubscription, plan);
        assertRecoveryMutationAllowed(userSubscription, true);
        if (checkoutGuard != null) checkoutGuard.checkMembership(clerkUserId, null);
        assertMembershipPaymentSettled(rechargeOrderMapper, clerkUserId, true);
        if (BillingEntitlementPolicy.requiresPaymentResolution(userSubscription.getStatus())
                && isRealStripeReference(userSubscription.getStripeSubscriptionId())) {
            if (isIncompleteSubscription(userSubscription)) {
                SubscriptionPlanEntity pricedPlan = pricedPlanForSale(plan, true);
                CheckoutSessionResult reusable = reusableInitialCheckoutForIncomplete(
                        clerkUserId, pricedPlan, resumeToken, InitialCheckoutMode.RESUME);
                if (reusable != null) {
                    confirmInitialPurchase(clerkUserId, pricedPlan);
                    return reusable;
                }
            }
            throw new BillingDomainException(
                    "PAYMENT_RESOLUTION_REQUIRED",
                    "Resolve the existing subscription payment before changing plans");
        }
        if (hasBlockingStripeSubscription(userSubscription)) {
            rejectUnsupportedPaidPlanTarget(userSubscription, plan);
            return createManualUpgradeCheckout(
                    clerkUserId,
                    customerEmail,
                    plan,
                    userSubscription,
                    requestedSuccessUrl,
                    requestedCancelUrl,
                    resumeToken);
        }

        assertLapsedCheckoutAllowed(userSubscription, plan);

        boolean oneTimeProTrialCheckout = introTrialEnabled && isOneTimeProTrialPlan(plan);
        plan = pricedPlanForSale(plan, true);
        confirmInitialPurchase(clerkUserId, plan);
        if (oneTimeProTrialCheckout) {
            return createOneTimeProTrialCheckout(
                    clerkUserId,
                    customerEmail,
                    planCode,
                    plan,
                    userSubscription,
                    requestedSuccessUrl,
                    requestedCancelUrl,
                    resumeToken);
        }

        boolean introTrialCheckout = introTrialEnabled && isIntroTrialPlan(plan);
        String conversionPlanCode = introTrialCheckout ? resolveConversionPlanCode(plan) : null;
        String orderType = introTrialCheckout
                ? IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL
                : "subscription_initial";
        String purchaseType = introTrialCheckout
                ? IntroTrialPlans.PURCHASE_TYPE_INTRO_TRIAL
                : "subscription";

        // Do not close a valid formal Checkout when the requested trial cannot be sold.
        if (introTrialCheckout) {
            assertIntroTrialEligible(userSubscription, userSubscription.getStripeCustomerId());
        }
        CheckoutSessionResult reusableCheckout = findReusableInitialCheckout(
                clerkUserId, planCode, plan, resumeToken, orderType, InitialCheckoutMode.CREATE, userSubscription.getStripeCustomerId());
        if (reusableCheckout != null) {
            return reusableCheckout;
        }

        String previousCustomer = userSubscription.getStripeCustomerId();
        String customerId = ensureStripeCustomer(userSubscription, clerkUserId, customerEmail);
        if (introTrialCheckout && !Objects.equals(previousCustomer, customerId)) {
            assertIntroTrialEligible(userSubscription, customerId);
        }
        String finalSuccessUrl = resolveCheckoutSuccessUrl(requestedSuccessUrl, resumeToken);
        String finalCancelUrl = resolveCheckoutCancelUrl(requestedCancelUrl);
        SessionCreateParams.SubscriptionData.Builder subscriptionDataBuilder =
                SessionCreateParams.SubscriptionData.builder()
                        .putMetadata("purchase_type", purchaseType)
                        .putMetadata("pricing_region", pricingService.pricingRegion())
                        .putMetadata("clerk_user_id", clerkUserId)
                        .putMetadata("plan_code", planCode);
        for (Map.Entry<String, String> entry : zoneMetadata(plan.getStripePriceId()).entrySet()) {
            subscriptionDataBuilder.putMetadata(entry.getKey(), entry.getValue());
        }
        if (introTrialCheckout) {
            subscriptionDataBuilder
                    .putMetadata("conversion_plan_code", conversionPlanCode)
                    .putMetadata("change_type", IntroTrialPlans.SCHEDULE_CHANGE_TYPE_INTRO_CONVERSION);
        }
        SessionCreateParams.SubscriptionData subscriptionData = subscriptionDataBuilder.build();
        SessionCreateParams params = buildSubscriptionCheckoutParams(
                clerkUserId,
                customerId,
                planCode,
                plan,
                finalSuccessUrl,
                finalCancelUrl,
                subscriptionData,
                purchaseType,
                conversionPlanCode);

        try {
            return createInitialSubscriptionCheckout(
                    clerkUserId,
                    planCode,
                    plan,
                    resumeToken,
                    params,
                    orderType);
        } catch (StripeException e) {
            if (shouldRetrySubscriptionCheckoutWithFreshCustomer(userSubscription, e)) {
                UserSubscriptionEntity retrySubscription = userSubscription;
                if (!clearStoredStripeCustomer(userSubscription)) {
                    retrySubscription = getOrCreateUserSubscription(clerkUserId);
                }
                String retriedCustomerId = ensureStripeCustomer(retrySubscription, clerkUserId, customerEmail);
                if (introTrialCheckout) {
                    assertIntroTrialEligible(retrySubscription, retriedCustomerId);
                }
                SessionCreateParams retriedParams = buildSubscriptionCheckoutParams(
                        clerkUserId,
                        retriedCustomerId,
                        planCode,
                        plan,
                        finalSuccessUrl,
                        finalCancelUrl,
                        subscriptionData,
                        purchaseType,
                        conversionPlanCode);
                try {
                    return createInitialSubscriptionCheckout(
                            clerkUserId,
                            planCode,
                            plan,
                            resumeToken,
                            retriedParams,
                            orderType);
                } catch (StripeException retryException) {
                    throw stripeFailure("Create subscription Checkout failed", retryException);
                }
            }
            throw stripeFailure("Create subscription Checkout failed", e);
        }
    }

    private boolean shouldUseMockCheckout() {
        return billingCheckoutMockEnabled && !isStripeConfigured();
    }

    private SessionCreateParams buildSubscriptionCheckoutParams(
            String clerkUserId,
            String customerId,
            String planCode,
            SubscriptionPlanEntity plan,
            String finalSuccessUrl,
            String finalCancelUrl,
            SessionCreateParams.SubscriptionData subscriptionData,
            String purchaseType,
            String conversionPlanCode) {
        return buildSubscriptionCheckoutParams(clerkUserId, customerId, planCode, plan, finalSuccessUrl, finalCancelUrl,
                subscriptionData, purchaseType, conversionPlanCode, Map.of(), null);
    }

    private SessionCreateParams buildSubscriptionCheckoutParams(
            String clerkUserId, String customerId, String planCode, SubscriptionPlanEntity plan,
            String finalSuccessUrl, String finalCancelUrl, SessionCreateParams.SubscriptionData subscriptionData,
            String purchaseType, String conversionPlanCode, Map<String, String> metadata, Long expiresAt) {
        SessionCreateParams.Builder builder = SessionCreateParams.builder()
                .putMetadata("checkout_attempt_id", UUID.randomUUID().toString())
                .setMode(SessionCreateParams.Mode.SUBSCRIPTION)
                .setCurrency(plan.getCurrency())
                .setAllowPromotionCodes(true)
                .setCustomer(customerId)
                .setClientReferenceId(clerkUserId)
                .setSuccessUrl(finalSuccessUrl)
                .setCancelUrl(finalCancelUrl)
                .addLineItem(SessionCreateParams.LineItem.builder()
                        .setPrice(plan.getStripePriceId())
                        .setQuantity(1L)
                        .build())
                .putMetadata("purchase_type", purchaseType)
                .putMetadata("pricing_region", pricingService.pricingRegion())
                .putMetadata("clerk_user_id", clerkUserId)
                .putMetadata("plan_code", planCode)
                .setSubscriptionData(subscriptionData);
        putAllMetadata(builder, zoneMetadata(plan.getStripePriceId()));
        putAllMetadata(builder, metadata);
        if (expiresAt != null) builder.setExpiresAt(expiresAt);
        applyCheckoutProductDescription(builder, plan.getStripeProductId(), plan.getPlanCode(), plan.getCurrency());
        if (IntroTrialPlans.PURCHASE_TYPE_INTRO_TRIAL.equals(purchaseType)) {
            builder.putMetadata("conversion_plan_code", conversionPlanCode)
                    .putMetadata("change_type", IntroTrialPlans.SCHEDULE_CHANGE_TYPE_INTRO_CONVERSION);
        }
        return builder.build();
    }

    private CheckoutSessionResult createInitialSubscriptionCheckout(
            String clerkUserId,
            String planCode,
            SubscriptionPlanEntity plan,
            String resumeToken,
            SessionCreateParams params,
            String orderType) throws StripeException {
        Session session = createStripeCheckoutSession(params);
        try {
            insertPendingOrder(
                    clerkUserId,
                    orderType,
                    "subscription",
                    planCode,
                    planCode,
                    null,
                    0L,
                    null,
                    plan.getPriceCents(),
                    plan.getCurrency(),
                    session.getId(),
                    null,
                    session.getSubscription());
        } catch (RuntimeException e) {
            expireCheckoutAfterPersistenceFailure(session, e);
            throw e;
        }
        return CheckoutSessionResult.builder()
                .checkoutKind("session")
                .sessionId(session.getId())
                .referenceId(session.getId())
                .checkoutUrl(session.getUrl())
                .expiresAt(session.getExpiresAt())
                .resumeToken(resumeToken)
                .quotedAmountCents(plan.getPriceCents())
                .build();
    }

    private enum InitialCheckoutMode { QUOTE, RESUME, CREATE }

    private CheckoutSessionResult findReusableInitialCheckout(
            String clerkUserId,
            String planCode,
            SubscriptionPlanEntity plan,
            String resumeToken,
            String orderType,
            InitialCheckoutMode mode, String lockedCustomer) {
        // Resuming a real payment needs a locked read but cannot close another page.
        boolean expireWhenUnusable = mode == InitialCheckoutMode.CREATE;
        var pendingOrders = membershipCheckoutOrders(rechargeOrderMapper, clerkUserId, mode != InitialCheckoutMode.QUOTE);
        Session reusable = null;
        Map<Long, Session> toClose = new LinkedHashMap<>();
        try {
            for (var order : pendingOrders) {
                if (!clerkUserId.equals(order.getClerkUserId())) throw initialPaymentPending();
                boolean formalPurchase = expireWhenUnusable && "subscription_initial".equals(orderType)
                        && "subscription_initial".equals(order.getOrderType());
                if (!hasText(order.getStripeSessionId())) {
                    if (formalPurchase) recordInitialReviewAfterRollback(order, InitialPaymentCheck.Result.MISSING_SESSION);
                    throw initialPaymentPending();
                }
                Session session;
                if (formalPurchase) {
                    session = inspectInitialCheckout(order, lockedCustomer);
                    if (session == null) continue; // Confirmed terminal, never reuse or expire remotely.
                } else {
                    session = retrieveStripeCheckoutSession(order.getStripeSessionId());
                    verifyUnpaidCheckout(order, session);
                }
                if ("expired".equals(session.getStatus())) {
                    if (expireWhenUnusable) toClose.put(order.getId(), session);
                    continue;
                }
                if (reusable == null && orderType.equals(order.getOrderType()) && planCode.equals(order.getPlanCode())
                        && hasText(session.getUrl()) && session.getExpiresAt() != null
                        && session.getExpiresAt() > Instant.now().getEpochSecond()
                        && matchesCheckoutSnapshot(session, order, plan.getPriceCents(), plan.getCurrency(), plan.getStripePriceId())) {
                    reusable = session;
                } else if (expireWhenUnusable) {
                    toClose.put(order.getId(), session);
                } else {
                    return null; // An incomplete contract can only resume its own unambiguous Checkout.
                }
            }
            for (var entry : toClose.entrySet()) {
                Session old = entry.getValue();
                if ("open".equals(old.getStatus())) {
                    expireAndVerifyUnpaid(old);
                }
                markCheckoutOrderExpired(entry.getKey(), "stripe_session_not_reusable");
            }
        } catch (StripeException e) {
            throw stripeFailure("Inspect or close existing subscription Checkout failed", e);
        }
        if (reusable == null) return null;
        return CheckoutSessionResult.builder()
                .checkoutKind("session")
                .sessionId(reusable.getId())
                .referenceId(reusable.getId())
                .checkoutUrl(reusable.getUrl())
                .expiresAt(reusable.getExpiresAt())
                .resumeToken(resumeToken)
                .quotedAmountCents(plan.getPriceCents())
                .build();
    }

    InitialPaymentHistory initialPaymentHistory(String invoice) throws StripeException {
        return InitialPaymentHistory.Reader.retrieve(invoice);
    }

    com.stripe.model.ChargeCollection initialPaymentCharges(String payment) throws StripeException {
        return Charge.list(Map.of("payment_intent", payment, "limit", 100L));
    }

    boolean hasConflictingInitialReceipt(RechargeOrderEntity order, String subscription, String invoice, String payment) {
        Long others = rechargeOrderMapper.selectCount(new LambdaQueryWrapper<RechargeOrderEntity>()
                .ne(RechargeOrderEntity::getId, order.getId())
                .and(q -> q.eq(RechargeOrderEntity::getStripeSessionId, order.getStripeSessionId())
                        .or().eq(RechargeOrderEntity::getStripeSubscriptionId, subscription)
                        .or().eq(RechargeOrderEntity::getStripeInvoiceId, invoice)
                        .or().eq(RechargeOrderEntity::getStripePaymentIntentId, payment)));
        return others == null || others != 0 || studyPaymentEvents.hasInitialPaymentEvidence(
                order.getStripeSessionId(), invoice, payment);
    }

    // The member and candidate orders are already locked. Do not release a different row or
    // overwrite a receipt. The release rolls back with the replacement Checkout on any error.
    Session inspectInitialCheckout(RechargeOrderEntity order, String customer) {
        InitialPaymentCheck.Result result;
        try {
            var page = retrieveStripeCheckoutSession(order.getStripeSessionId());
            if (page == null) {
                result = InitialPaymentCheck.Result.LOOKUP_FAILED;
            } else if ("complete".equals(page.getStatus()) && "unpaid".equals(page.getPaymentStatus())) {
                result = InitialPaymentCheck.verify(this, order, page, customer);
            } else {
                try {
                    verifyUnpaidCheckout(order, page);
                } catch (BillingDomainException blocked) {
                    recordInitialReviewAfterRollback(order, InitialPaymentCheck.Result.IDENTITY);
                    throw blocked;
                }
                return page;
            }
        } catch (StripeException | com.google.gson.JsonParseException e) {
            log.warn("Cannot verify initial payment order={} error={}", order.getId(), e.getClass().getSimpleName());
            result = InitialPaymentCheck.Result.LOOKUP_FAILED;
        }
        if (result != InitialPaymentCheck.Result.FAILED_FINAL) {
            if (result != InitialPaymentCheck.Result.STILL_PENDING) {
                recordInitialReviewAfterRollback(order, result);
            }
            throw initialPaymentPending();
        }
        int changed = rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getId, order.getId())
                .eq(RechargeOrderEntity::getClerkUserId, order.getClerkUserId())
                .eq(RechargeOrderEntity::getOrderType, "subscription_initial")
                .eq(RechargeOrderEntity::getStripeSessionId, order.getStripeSessionId())
                .eq(RechargeOrderEntity::getStatus, order.getStatus())
                .isNull(RechargeOrderEntity::getPaidAt)
                .set(RechargeOrderEntity::getStatus, "checkout_expired")
                .set(RechargeOrderEntity::getFailureReason, InitialPaymentCheck.RELEASE_REASON)
                .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
        if (changed != 1) throw initialPaymentPending();
        return null;
    }

    // The rejected purchase rolls back. Wait for its order lock to be released before
    // storing a single review marker, without suppressing a later successful webhook.
    private void recordInitialReviewAfterRollback(RechargeOrderEntity order, InitialPaymentCheck.Result reason) {
        if (!TransactionSynchronizationManager.isSynchronizationActive() || transactionManager == null) {
            log.warn("Initial checkout requires review order={} reason={}", order.getId(), reason);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status != STATUS_ROLLED_BACK) return;
                var tx = new TransactionTemplate(transactionManager);
                tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                try {
                    tx.executeWithoutResult(s -> {
                        if (rechargeOrderMapper.flagInitialCheckoutReview(order.getId(), order.getClerkUserId(),
                                order.getStripeSessionId(), order.getStatus(), reason.name()) == 1) {
                            log.warn("Initial checkout requires review order={} reason={}", order.getId(), reason);
                        }
                    });
                } catch (RuntimeException failure) {
                    log.error("Initial checkout review persist failed order={} reason={}", order.getId(), reason, failure);
                }
            }
        });
    }

    private BillingDomainException initialPaymentPending() {
        return new BillingDomainException("SUBSCRIPTION_CHANGE_PENDING",
                "The existing subscription payment must be verified first");
    }

    /**
     * An unpaid Checkout leaves the subscription incomplete and the member unable to buy anything,
     * so resume that still-open session for the same plan before requiring a payment resolution.
     */
    private CheckoutSessionResult reusableInitialCheckoutForIncomplete(
            String clerkUserId,
            SubscriptionPlanEntity pricedPlan,
            String resumeToken,
            InitialCheckoutMode mode) {
        String orderType;
        if (introTrialEnabled && isOneTimeProTrialPlan(pricedPlan)) {
            orderType = IntroTrialPlans.ORDER_TYPE_PRO_TRIAL_ONCE;
        } else if (introTrialEnabled && isIntroTrialPlan(pricedPlan)) {
            orderType = IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL;
        } else {
            orderType = "subscription_initial";
        }
        return findReusableInitialCheckout(
                clerkUserId, pricedPlan.getPlanCode(), pricedPlan, resumeToken, orderType, mode, null);
    }

    private boolean isIncompleteSubscription(UserSubscriptionEntity subscription) {
        return subscription != null && "incomplete".equalsIgnoreCase(subscription.getStatus());
    }

    private void markCheckoutOrderExpired(Long orderId, String reason) {
        rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getId, orderId)
                .set(RechargeOrderEntity::getStatus, "checkout_expired")
                .set(RechargeOrderEntity::getFailureReason, reason)
                .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
    }

    private CheckoutSessionResult createMockSubscriptionCheckout(
            String clerkUserId,
            SubscriptionPlanEntity plan,
            UserSubscriptionEntity current,
            String requestedSuccessUrl,
            String resumeToken) {
        var createdAt = java.time.ZonedDateTime.now();
        LocalDateTime now = createdAt.toLocalDateTime();
        String periodTimeZone = createdAt.getOffset().getId();
        String sessionId = "mock_cs_" + UUID.randomUUID().toString().replace("-", "");
        String customerId = hasText(current.getStripeCustomerId())
                ? current.getStripeCustomerId()
                : "mock_cus_" + UUID.randomUUID().toString().replace("-", "");
        boolean oneTimeProTrial = isOneTimeProTrialPlan(plan);
        boolean introTrial = isIntroTrialPlan(plan);
        String subscriptionId = oneTimeProTrial
                ? null
                : (hasText(current.getStripeSubscriptionId())
                        ? current.getStripeSubscriptionId()
                        : "mock_sub_" + UUID.randomUUID().toString().replace("-", ""));
        String conversionPlanCode = introTrial && !oneTimeProTrial ? resolveConversionPlanCode(plan) : null;
        LocalDateTime currentPeriodEnd = introTrial
                ? now.plusDays(IntroTrialPlans.resolveTrialDays(plan.getTrialDays()))
                : resolvePeriodEnd(now, plan.getBillingInterval());
        LocalDateTime quotaPeriodEnd = introTrial
                ? currentPeriodEnd
                : ("year".equals(plan.getBillingInterval()) ? now.plusMonths(1) : currentPeriodEnd);
        LocalDateTime introTrialUsedAt = introTrial
                ? (current.getIntroTrialUsedAt() == null ? now : current.getIntroTrialUsedAt())
                : current.getIntroTrialUsedAt();
        String subscriptionPhase = introTrial
                ? IntroTrialPlans.PHASE_INTRO
                : IntroTrialPlans.PHASE_STANDARD;
        String orderType = oneTimeProTrial
                ? IntroTrialPlans.ORDER_TYPE_PRO_TRIAL_ONCE
                : (introTrial ? IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL : "subscription_initial");
        String quotaSourceId = oneTimeProTrial ? sessionId : subscriptionId;

        userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, current.getId())
                .set(UserSubscriptionEntity::getTier, plan.getTier())
                .set(UserSubscriptionEntity::getPlanCode, plan.getPlanCode())
                .set(UserSubscriptionEntity::getStatus, "active")
                .set(UserSubscriptionEntity::getStripeCustomerId, customerId)
                .set(UserSubscriptionEntity::getStripeSubscriptionId, subscriptionId)
                .set(UserSubscriptionEntity::getStripeScheduleId, null)
                .set(UserSubscriptionEntity::getCurrentPeriodStart, now)
                .set(UserSubscriptionEntity::getCurrentPeriodEnd, currentPeriodEnd)
                .set(UserSubscriptionEntity::getQuotaPeriodStart, now)
                .set(UserSubscriptionEntity::getQuotaPeriodEnd, quotaPeriodEnd)
                .set(UserSubscriptionEntity::getCurrentPeriodTimeZone, periodTimeZone)
                .set(UserSubscriptionEntity::getQuotaPeriodTimeZone, periodTimeZone)
                .set(UserSubscriptionEntity::getCancelAtPeriodEnd, false)
                .set(UserSubscriptionEntity::getPendingPlanCode, conversionPlanCode)
                .set(UserSubscriptionEntity::getPendingEffectiveAt,
                        introTrial && !oneTimeProTrial ? currentPeriodEnd : null)
                .set(UserSubscriptionEntity::getPendingUpgradeOrderNo, null)
                .set(UserSubscriptionEntity::getPendingUpgradeExpiresAt, null)
                .set(UserSubscriptionEntity::getIntroTrialUsedAt, introTrialUsedAt)
                .set(UserSubscriptionEntity::getSubscriptionPhase, subscriptionPhase)
                .set(UserSubscriptionEntity::getLastSyncedAt, now)
                .set(UserSubscriptionEntity::getUpdatedAt, now));
        current.setTier(plan.getTier());
        current.setPlanCode(plan.getPlanCode());
        current.setStatus("active");
        current.setStripeCustomerId(customerId);
        current.setStripeSubscriptionId(subscriptionId);
        current.setStripeScheduleId(null);
        current.setCurrentPeriodStart(now);
        current.setCurrentPeriodEnd(currentPeriodEnd);
        current.setQuotaPeriodStart(now);
        current.setQuotaPeriodEnd(quotaPeriodEnd);
        current.setCurrentPeriodTimeZone(periodTimeZone);
        current.setQuotaPeriodTimeZone(periodTimeZone);
        current.setCancelAtPeriodEnd(false);
        current.setPendingPlanCode(conversionPlanCode);
        current.setPendingEffectiveAt(introTrial && !oneTimeProTrial ? currentPeriodEnd : null);
        current.setPendingUpgradeOrderNo(null);
        current.setPendingUpgradeExpiresAt(null);
        current.setIntroTrialUsedAt(introTrialUsedAt);
        current.setSubscriptionPhase(subscriptionPhase);
        current.setLastSyncedAt(now);
        current.setUpdatedAt(now);

        insertCompletedMockSubscriptionOrder(clerkUserId, plan, sessionId, subscriptionId, now, orderType);
        planQuotaService.resetFromPaidInvoice(
                clerkUserId,
                quotaSourceId,
                plan.getPlanCode(),
                now.toInstant(ZoneOffset.UTC),
                quotaPeriodEnd.toInstant(ZoneOffset.UTC),
                sessionId,
                orderType);

        String checkoutUrl = resolveMockCheckoutSuccessUrl(
                resolveCheckoutSuccessUrl(requestedSuccessUrl, resumeToken),
                sessionId);
        return CheckoutSessionResult.builder()
                .checkoutKind("session")
                .sessionId(sessionId)
                .referenceId(sessionId)
                .checkoutUrl(checkoutUrl)
                .expiresAt(now.plusMinutes(30).toEpochSecond(ZoneOffset.UTC))
                .resumeToken(resumeToken)
                .quotedAmountCents(plan.getPriceCents())
                .build();
    }

    @Override
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public CheckoutSessionResult createAddonCheckout(
            String clerkUserId,
            String customerEmail,
            String addonCode,
            String requestedSuccessUrl,
            String requestedCancelUrl,
            String resumeToken) {
        requireStripeConfigured();
        UserSubscriptionEntity userSubscription = userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        assertRecoveryFeatureAllowed(userSubscription, "addon_purchase");
        if (!isPaidMember(userSubscription)) {
            throw new BillingDomainException("ADDON_REQUIRES_PAID_MEMBER", "A paid subscription is required");
        }
        AddonPackageDefEntity addon = requireAddon(addonCode);
        // Catalog lookup can be case-insensitive. The purchase scope and stored SKU must agree.
        addonCode = addon.getAddonCode();
        addon = pricedAddonForContract(userSubscription, addon, currencyForMember(clerkUserId));
        if (pricingService.isEnabled() || BillingPricingContext.confirmation() != null) pricingService.assertConfirmed(simpleQuote(clerkUserId, "addon", addonCode,
                addon.getCurrency(), addon.getPriceCents(), null, null, null,
                zoneQuoteContext(addon.getStripePriceId(), addon.getStripePriceId())));
        CheckoutSessionResult existing = reusableAddon(userSubscription, addon, resumeToken);
        if (existing != null) return existing;
        String customerId = ensureStripeCustomer(userSubscription, clerkUserId, customerEmail);

        Session session;
        try {
            session = createStripeCheckoutSession(buildAddonCheckoutParams(
                    clerkUserId,
                    addonCode,
                    requestedSuccessUrl,
                    requestedCancelUrl,
                    resumeToken,
                    addon,
                    customerId));
        } catch (StripeException e) {
            if (!isMissingStripeCustomer(e) || !clearStoredStripeCustomer(userSubscription)) {
                throw stripeFailure("Create add-on Checkout failed", e);
            }
            UserSubscriptionEntity retrySubscription = getOrCreateUserSubscription(clerkUserId);
            String retriedCustomerId = ensureStripeCustomer(retrySubscription, clerkUserId, customerEmail);
            try {
                session = createStripeCheckoutSession(buildAddonCheckoutParams(
                        clerkUserId,
                        addonCode,
                        requestedSuccessUrl,
                        requestedCancelUrl,
                        resumeToken,
                        addon,
                        retriedCustomerId));
                userSubscription = retrySubscription;
            } catch (StripeException retryException) {
                throw stripeFailure("Create add-on Checkout failed", retryException);
            }
        }
        try {
            insertPendingOrder(
                    clerkUserId,
                    "addon",
                    addon.getFeatureCode(),
                    addonCode,
                    null,
                    addonCode,
                    addon.getQuotaAmount(),
                    addon.getValidityMonths(),
                    addon.getPriceCents(),
                    addon.getCurrency(),
                    session.getId(),
                    session.getPaymentIntent(),
                    userSubscription.getStripeSubscriptionId());
        } catch (RuntimeException e) {
            expireCheckoutAfterPersistenceFailure(session, e);
            throw e;
        }
        return CheckoutSessionResult.builder()
                .checkoutKind("session")
                .sessionId(session.getId())
                .referenceId(session.getId())
                .checkoutUrl(session.getUrl())
                .expiresAt(session.getExpiresAt())
                .resumeToken(resumeToken)
                .build();
    }

    // A fulfilled pack does not consume the next purchase. Serialize only outstanding
    // orders for this SKU, retaining their original validity and quota snapshots.
    private CheckoutSessionResult reusableAddon(UserSubscriptionEntity member, AddonPackageDefEntity addon,
                                                 String resumeToken) {
        var pending = lockCheckoutOrders(rechargeOrderMapper, new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getClerkUserId, member.getClerkUserId())
                .eq(RechargeOrderEntity::getOrderType, "addon")
                .eq(RechargeOrderEntity::getAddonCode, addon.getAddonCode())
                .in(RechargeOrderEntity::getStatus, "pending", "pending_checkout", "checkout_created",
                        "paid", "quota_failed", "review_required", "refund_pending"));
        Session reusable = null;
        Map<Long, Session> close = new LinkedHashMap<>();
        try {
            for (var order : pending) {
                if (!OPEN_CHECKOUT_STATES.contains(order.getStatus()) || !hasText(order.getStripeSessionId())) {
                    throw initialPaymentPending();
                }
                Session page = retrieveStripeCheckoutSession(order.getStripeSessionId());
                verifyUnpaidCheckout(order, page);
                if (!"expired".equals(page.getStatus()) && !Objects.equals(member.getStripeCustomerId(), page.getCustomer())) {
                    throw initialPaymentPending();
                }
                if (reusable == null && "open".equals(page.getStatus()) && hasText(page.getUrl())
                        && page.getExpiresAt() != null && page.getExpiresAt() > Instant.now().getEpochSecond()
                        && Objects.equals(member.getStripeSubscriptionId(), order.getStripeSubscriptionId())
                        && Objects.equals(addon.getValidityMonths(), order.getValidityMonthsSnapshot())
                        && Objects.equals(addon.getFeatureCode(), order.getFeatureCode())
                        && Objects.equals(addon.getQuotaAmount(), order.getQuotaAmount())
                        && matchesCheckoutSnapshot(page, order, addon.getPriceCents(), addon.getCurrency(), addon.getStripePriceId())) {
                    reusable = page;
                } else {
                    close.put(order.getId(), page);
                }
            }
            for (var entry : close.entrySet()) {
                if ("open".equals(entry.getValue().getStatus())) expireAndVerifyUnpaid(entry.getValue());
                markCheckoutOrderExpired(entry.getKey(), "stripe_session_not_reusable");
            }
        } catch (StripeException | BillingDomainException e) {
            throw new BillingDomainException("PAYMENT_PROCESSING", "Previous add-on checkout is unverified", e);
        }
        if (reusable == null) return null;
        return CheckoutSessionResult.builder().checkoutKind("session").sessionId(reusable.getId())
                .referenceId(reusable.getId()).checkoutUrl(reusable.getUrl()).expiresAt(reusable.getExpiresAt())
                .resumeToken(resumeToken).build();
    }

    private SessionCreateParams buildAddonCheckoutParams(
            String clerkUserId,
            String addonCode,
            String requestedSuccessUrl,
            String requestedCancelUrl,
            String resumeToken,
            AddonPackageDefEntity addon,
            String customerId) {
        Map<String, String> zoneMetadata = zoneMetadata(addon.getStripePriceId());
        SessionCreateParams.PaymentIntentData.Builder paymentIntentDataBuilder =
                SessionCreateParams.PaymentIntentData.builder()
                        .putMetadata("purchase_type", "addon")
                        .putMetadata("pricing_region", pricingService.pricingRegion())
                        .putMetadata("clerk_user_id", clerkUserId)
                        .putMetadata("addon_code", addonCode);
        for (Map.Entry<String, String> entry : zoneMetadata.entrySet()) {
            paymentIntentDataBuilder.putMetadata(entry.getKey(), entry.getValue());
        }
        SessionCreateParams.InvoiceCreation.InvoiceData.Builder invoiceDataBuilder =
                SessionCreateParams.InvoiceCreation.InvoiceData.builder()
                        .setDescription("Add-on purchase: " + addonCode)
                        .putMetadata("purchase_type", "addon")
                        .putMetadata("pricing_region", pricingService.pricingRegion())
                        .putMetadata("clerk_user_id", clerkUserId)
                        .putMetadata("addon_code", addonCode);
        for (Map.Entry<String, String> entry : zoneMetadata.entrySet()) {
            invoiceDataBuilder.putMetadata(entry.getKey(), entry.getValue());
        }
        SessionCreateParams.Builder builder = SessionCreateParams.builder()
                .putMetadata("checkout_attempt_id", UUID.randomUUID().toString())
                .setMode(SessionCreateParams.Mode.PAYMENT)
                .setCurrency(addon.getCurrency())
                .setAllowPromotionCodes(true)
                .setCustomer(customerId)
                .setClientReferenceId(clerkUserId)
                .setSuccessUrl(resolveCheckoutSuccessUrl(requestedSuccessUrl, resumeToken))
                .setCancelUrl(resolveCheckoutCancelUrl(requestedCancelUrl))
                .addLineItem(SessionCreateParams.LineItem.builder()
                        .setPrice(addon.getStripePriceId())
                        .setQuantity(1L)
                        .build())
                .putMetadata("purchase_type", "addon")
                .putMetadata("pricing_region", pricingService.pricingRegion())
                .putMetadata("clerk_user_id", clerkUserId)
                .putMetadata("addon_code", addonCode)
                .setPaymentIntentData(paymentIntentDataBuilder.build())
                .setInvoiceCreation(SessionCreateParams.InvoiceCreation.builder()
                        .setEnabled(true)
                        .setInvoiceData(invoiceDataBuilder.build())
                        .build());
        putAllMetadata(builder, zoneMetadata);
        return builder.build();
    }

    // ---------------------------------------------------------------------
    // Study Pass：一次性题库通行证
    //
    // 与订阅完全解耦——不要求付费会员身份，也不读写 user_subscriptions。
    // 权限只在 account 响应里合并成 canReadStudyLibrary，通行证本身不产生
    // 任何工具额度、add-on 或输出类型权益。
    // ---------------------------------------------------------------------

    @Override
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public CheckoutSessionResult createStudyPassCheckout(
            String clerkUserId,
            String customerEmail,
            String passCode,
            String requestedSuccessUrl,
            String requestedCancelUrl,
            String resumeToken) {
        requireStripeConfigured();
        userSubscriptionBootstrapService.ensureExists(clerkUserId);
        UserSubscriptionEntity userSubscription = userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        if (userSubscription == null) {
            throw new IllegalStateException("Study Pass user lock unavailable");
        }
        // Acquire the lock before any consistent read in this transaction.
        StudyPassProductEntity product = requireStudyPassProduct(passCode);
        passCode = product.getPassCode();
        product = pricedStudyPassForSale(product, pricingService.newPurchaseCurrency());
        if (pricingService.isEnabled() || BillingPricingContext.confirmation() != null) pricingService.assertConfirmed(simpleQuote(clerkUserId, "study_pass", passCode,
                product.getCurrency(), product.getPriceCents(), "subscription".equals(product.getBillingType()) ? "month" : null,
                null, "subscription".equals(product.getBillingType()) ? product.getPriceCents() : null,
                zoneQuoteContext(product.getStripePriceId(), product.getStripePriceId())));
        LocalDateTime now = LocalDateTime.now();
        if (findActiveStudyPass(clerkUserId, now) != null) {
            throw new BillingDomainException(
                    "STUDY_PASS_ALREADY_ACTIVE",
                    "An active Study Pass already exists for this user");
        }
        if (hasStudyMembership(userSubscription)) {
            throw new BillingDomainException("STUDY_PASS_ALREADY_ACTIVE", "Study reading is included in your membership");
        }
        CheckoutSessionResult pending = findReusableStudyPassCheckout(clerkUserId, resumeToken, product);
        if (pending != null) return pending;
        StudyPassEntity reservation = null;
        if ("subscription".equals(product.getBillingType())) {
            validateStudyPassRecurringPrice(product);
            StudyPassEntity latest = findLatestStudyPass(clerkUserId, true);
            if (latest != null && hasText(latest.getStripeSubscriptionId())
                    && !List.of("canceled", "superseded", "refunded").contains(latest.getStatus())) {
                throw new BillingDomainException("STUDY_PASS_ALREADY_ACTIVE", "Manage your existing Study Pass subscription first");
            }
            String purchaseKey = UUID.nameUUIDFromBytes((clerkUserId + ":" + product.getStripePriceId() + ":" + product.getCurrency() + ":"
                    + (latest == null ? "initial" : latest.getId())).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
            reservation = new StudyPassEntity();
            reservation.setClerkUserId(clerkUserId);
            reservation.setPassCode(passCode);
            reservation.setPurchaseKey(purchaseKey);
            reservation.setStatus("pending");
            reservation.setStartedAt(now);
            reservation.setExpiresAt(now);
            reservation.setCancelAtPeriodEnd(false);
            reservation.setStripePriceId(product.getStripePriceId());
            reservation.setRenewalPriceCents(product.getPriceCents());
            reservation.setRenewalCurrency(product.getCurrency());
            var reservationZone = zonePricing.registryBinding(product.getStripePriceId()).orElse(null);
            reservation.setPricingZone(reservationZone == null ? null : reservationZone.zoneCode());
            reservation.setPriceVersion(reservationZone == null ? null : reservationZone.priceVersion());
            reservation.setPricingCountry(purchaseCountry());
            // Null identifies newly purchased monthly subscriptions; historical
            // 30-day subscriptions retain their saved billing_interval_days=30.
            reservation.setBillingIntervalDays(null);
            reservation.setCreatedAt(now);
            reservation.setUpdatedAt(now);
            studyPassMapper.insert(reservation);
        }
        String customerId = ensureStripeCustomer(userSubscription, clerkUserId, customerEmail);

        Session session;
        try {
            session = createStudyCheckout(buildStudyPassCheckoutParams(
                    clerkUserId,
                    passCode,
                    requestedSuccessUrl,
                    requestedCancelUrl,
                    resumeToken,
                    product,
                    customerId, reservation == null ? null : reservation.getPurchaseKey()), reservation);
        } catch (StripeException e) {
            if (!isMissingStripeCustomer(e) || !clearStoredStripeCustomer(userSubscription)) {
                throw stripeFailure("Create Study Pass Checkout failed", e);
            }
            UserSubscriptionEntity retrySubscription = getOrCreateUserSubscription(clerkUserId);
            String retriedCustomerId = ensureStripeCustomer(retrySubscription, clerkUserId, customerEmail);
            try {
                session = createStudyCheckout(buildStudyPassCheckoutParams(
                        clerkUserId,
                        passCode,
                        requestedSuccessUrl,
                        requestedCancelUrl,
                        resumeToken,
                        product,
                        retriedCustomerId, reservation == null ? null : reservation.getPurchaseKey()), reservation);
            } catch (StripeException retryException) {
                throw stripeFailure("Create Study Pass Checkout failed", retryException);
            }
        }
        try {
            // order_type='study_pass' 使这笔订单自动出现在 /v1/billing/records，
            // 前端 Bill 页签按 orderType 展示产品标签。
            RechargeOrderEntity order = insertPendingOrder(
                    clerkUserId,
                    "study_pass",
                    "study_pass",
                    passCode,
                    null,
                    null,
                    0L,
                    null,
                    product.getPriceCents(),
                    product.getCurrency(),
                    session.getId(),
                    session.getPaymentIntent(),
                    null);
            // biz_context 兼容旧解析：新增 zone 字段缺省不影响 validityDays 读取。
            Map<String, Object> passContext = new LinkedHashMap<>();
            passContext.put("validityDays", product.getValidityDays());
            var orderZone = zonePricing.registryBinding(product.getStripePriceId()).orElse(null);
            if (orderZone != null) {
                passContext.put("pricing_zone", orderZone.zoneCode());
                passContext.put("price_version", orderZone.priceVersion());
            }
            String purchaseCountry = purchaseCountry();
            if (purchaseCountry != null) {
                passContext.put("pricing_country", purchaseCountry);
            }
            order.setBizContext(GSON.toJson(passContext));
            rechargeOrderMapper.updateById(order);
            if (reservation != null) {
                reservation.setOrderId(order.getId());
                reservation.setStripeCheckoutSessionId(session.getId());
                studyPassMapper.updateById(reservation);
            }
        } catch (RuntimeException e) {
            expireCheckoutAfterPersistenceFailure(session, e);
            throw e;
        }
        return CheckoutSessionResult.builder()
                .checkoutKind("session")
                .sessionId(session.getId())
                .referenceId(session.getId())
                .checkoutUrl(session.getUrl())
                .expiresAt(session.getExpiresAt())
                .resumeToken(resumeToken)
                .build();
    }

    /** Called under the user's subscription-row lock, including for first-time buyers. */
    private CheckoutSessionResult findReusableStudyPassCheckout(String clerkUserId, String resumeToken, StudyPassProductEntity product) {
        var candidates = lockCheckoutOrders(rechargeOrderMapper, new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getClerkUserId, clerkUserId)
                .eq(RechargeOrderEntity::getOrderType, "study_pass")
                .in(RechargeOrderEntity::getStatus, "pending", "pending_checkout", "checkout_created",
                        "paid", "quota_failed", "review_required", "refund_pending"));
        Session reusable = null;
        Map<RechargeOrderEntity,Session> close = new LinkedHashMap<>();
        try {
            for (var pending : candidates) {
                if (!OPEN_CHECKOUT_STATES.contains(pending.getStatus())
                        || !hasText(pending.getStripeSessionId()) || !clerkUserId.equals(pending.getClerkUserId())) {
                    throw studyPaymentPending();
                }
                Session page = retrieveStripeCheckoutSession(pending.getStripeSessionId());
                if (page == null || !pending.getStripeSessionId().equals(page.getId())
                        || !clerkUserId.equals(page.getClientReferenceId()) || !"unpaid".equals(page.getPaymentStatus())) {
                    throw studyPaymentPending();
                }
                if ("complete".equals(page.getStatus()) && hasText(page.getSubscription())) {
                    Subscription remote = retrieveStudySubscription(page.getSubscription());
                    if (remote == null || !page.getSubscription().equals(remote.getId())
                            || !("canceled".equals(remote.getStatus()) || "incomplete_expired".equals(remote.getStatus()))) {
                        throw studyPaymentPending();
                    }
                } else if (!"open".equals(page.getStatus()) && !"expired".equals(page.getStatus())) {
                    throw studyPaymentPending();
                }
                if (reusable == null && "open".equals(page.getStatus())
                        && matchesCheckoutSnapshot(page, pending, product.getPriceCents(), product.getCurrency(), product.getStripePriceId())
                        && page.getExpiresAt() != null && page.getExpiresAt() > Instant.now().getEpochSecond()
                        && hasText(page.getUrl())) {
                    reusable = page;
                } else close.put(pending,page);
            }
            for (var entry : close.entrySet()) {
                var page = entry.getValue();
                if ("open".equals(page.getStatus())) expireAndVerifyUnpaid(page);
                boolean ended = "complete".equals(page.getStatus());
                markCheckoutOrderExpired(entry.getKey().getId(), ended ? "study_pass_subscription_ended" : "stripe_session_not_reusable");
                studyPassMapper.update(null, new LambdaUpdateWrapper<StudyPassEntity>()
                        .eq(StudyPassEntity::getStripeCheckoutSessionId, page.getId())
                        .eq(StudyPassEntity::getStatus, "pending")
                        .isNull(!ended, StudyPassEntity::getStripeSubscriptionId)
                        .set(StudyPassEntity::getStatus, "canceled"));
            }
        } catch (StripeException e) {
            throw stripeFailure("Inspect existing Study Pass Checkout failed", e);
        }
        if (reusable == null) return null;
        return CheckoutSessionResult.builder().checkoutKind("session")
                .sessionId(reusable.getId()).referenceId(reusable.getId()).checkoutUrl(reusable.getUrl())
                .expiresAt(reusable.getExpiresAt()).resumeToken(resumeToken).build();
    }

    private BillingDomainException studyPaymentPending() {
        return new BillingDomainException("STUDY_PASS_PAYMENT_PENDING", "Study Pass payment must be verified");
    }

    private SessionCreateParams buildStudyPassCheckoutParams(
            String clerkUserId,
            String passCode,
            String requestedSuccessUrl,
            String requestedCancelUrl,
            String resumeToken,
            StudyPassProductEntity product,
            String customerId, String purchaseKey) {
        Map<String, String> zoneMetadata = zoneMetadata(product.getStripePriceId());
        if ("subscription".equals(product.getBillingType())) {
            SessionCreateParams.SubscriptionData.Builder subscriptionDataBuilder =
                    SessionCreateParams.SubscriptionData.builder()
                            .putMetadata("purchase_type", "study_pass").putMetadata("pricing_region", pricingService.pricingRegion())
                            .putMetadata("clerk_user_id", clerkUserId)
                            .putMetadata("pass_code", passCode).putMetadata("purchase_key", purchaseKey);
            for (Map.Entry<String, String> entry : zoneMetadata.entrySet()) {
                subscriptionDataBuilder.putMetadata(entry.getKey(), entry.getValue());
            }
            SessionCreateParams.Builder builder = SessionCreateParams.builder()
                    .putMetadata("checkout_attempt_id", UUID.randomUUID().toString())
                    .setMode(SessionCreateParams.Mode.SUBSCRIPTION)
                    .setCurrency(product.getCurrency())
                    .setAllowPromotionCodes(true)
                    .setCustomer(customerId).setClientReferenceId(clerkUserId)
                    .setSuccessUrl(resolveCheckoutSuccessUrl(requestedSuccessUrl, resumeToken))
                    .setCancelUrl(resolveCheckoutCancelUrl(requestedCancelUrl))
                    .addLineItem(SessionCreateParams.LineItem.builder().setPrice(product.getStripePriceId()).setQuantity(1L).build())
                    .putMetadata("purchase_type", "study_pass").putMetadata("pricing_region", pricingService.pricingRegion())
                    .putMetadata("clerk_user_id", clerkUserId)
                    .putMetadata("pass_code", passCode)
                    .setSubscriptionData(subscriptionDataBuilder.build());
            putAllMetadata(builder, zoneMetadata);
            return builder.build();
        }
        SessionCreateParams.PaymentIntentData.Builder paymentIntentDataBuilder =
                SessionCreateParams.PaymentIntentData.builder()
                        .putMetadata("purchase_type", "study_pass")
                        .putMetadata("pricing_region", pricingService.pricingRegion())
                        .putMetadata("clerk_user_id", clerkUserId)
                        .putMetadata("pass_code", passCode);
        for (Map.Entry<String, String> entry : zoneMetadata.entrySet()) {
            paymentIntentDataBuilder.putMetadata(entry.getKey(), entry.getValue());
        }
        SessionCreateParams.InvoiceCreation.InvoiceData.Builder invoiceDataBuilder =
                SessionCreateParams.InvoiceCreation.InvoiceData.builder()
                        .setDescription("Study Pass: " + passCode)
                        .putMetadata("purchase_type", "study_pass")
                        .putMetadata("pricing_region", pricingService.pricingRegion())
                        .putMetadata("clerk_user_id", clerkUserId)
                        .putMetadata("pass_code", passCode);
        for (Map.Entry<String, String> entry : zoneMetadata.entrySet()) {
            invoiceDataBuilder.putMetadata(entry.getKey(), entry.getValue());
        }
        SessionCreateParams.Builder builder = SessionCreateParams.builder()
                .putMetadata("checkout_attempt_id", UUID.randomUUID().toString())
                .setMode(SessionCreateParams.Mode.PAYMENT)
                .setCurrency(product.getCurrency())
                .setAllowPromotionCodes(true)
                .setCustomer(customerId)
                .setClientReferenceId(clerkUserId)
                .setSuccessUrl(resolveCheckoutSuccessUrl(requestedSuccessUrl, resumeToken))
                .setCancelUrl(resolveCheckoutCancelUrl(requestedCancelUrl))
                .addLineItem(SessionCreateParams.LineItem.builder()
                        .setPrice(product.getStripePriceId())
                        .setQuantity(1L)
                        .build())
                .putMetadata("purchase_type", "study_pass")
                .putMetadata("pricing_region", pricingService.pricingRegion())
                .putMetadata("clerk_user_id", clerkUserId)
                .putMetadata("pass_code", passCode)
                .setPaymentIntentData(paymentIntentDataBuilder.build())
                .setInvoiceCreation(SessionCreateParams.InvoiceCreation.builder()
                        .setEnabled(true)
                        .setInvoiceData(invoiceDataBuilder.build())
                        .build());
        putAllMetadata(builder, zoneMetadata);
        return builder.build();
    }

    /** Stripe Billing owns renewals. These helpers use an instance client while the
     * established membership integration retains its pinned API/SDK contract. */
    private com.stripe.StripeClient studyStripe() {
        return new com.stripe.StripeClient(stripeSecretKey);
    }

    Session createStudyCheckout(SessionCreateParams params, StudyPassEntity reservation) throws StripeException {
        if (reservation == null) return createStripeCheckoutSession(params);
        RequestOptions options = RequestOptions.builder()
                .setIdempotencyKey("study-pass-checkout:" + reservation.getPurchaseKey() + ":"
                        + params.getMetadata().get("checkout_attempt_id")).build();
        return guardedCheckout(params, options, () -> studyStripe().checkout().sessions().create(params, options));
    }

    com.stripe.model.Price retrieveStudyPrice(String id) throws StripeException {
        return studyStripe().prices().retrieve(id, com.stripe.param.PriceRetrieveParams.builder().addExpand("currency_options").build());
    }

    void validateStudyPassRecurringPrice(StudyPassProductEntity product) {
        try {
            var price = retrieveStudyPrice(product.getStripePriceId());
            if (!Boolean.TRUE.equals(price.getActive()) || price.getRecurring() == null
                    || !"month".equals(price.getRecurring().getInterval())
                    || !Long.valueOf(1).equals(price.getRecurring().getIntervalCount())
                    || product.getPriceCents() != BillingPricingService.amountForCurrency(price, product.getCurrency())
                    || !product.getStripeProductId().equals(price.getProduct())) {
                throw new BillingDomainException("STUDY_PASS_PRICE_NOT_CONFIGURED", "Study Pass requires the configured recurring monthly price");
            }
        } catch (StripeException e) { throw stripeFailure("Validate Study Pass price failed", e); }
    }

    Subscription retrieveStudySubscription(String id) throws StripeException { return studyStripe().subscriptions().retrieve(id); }
    com.stripe.model.Invoice retrieveStudyInvoice(String id) throws StripeException { return studyStripe().invoices().retrieve(id); }
    Subscription cancelStudyStripe(String id, boolean atPeriodEnd) throws StripeException {
        if (atPeriodEnd) return studyStripe().subscriptions().update(id,
                SubscriptionUpdateParams.builder().setCancelAtPeriodEnd(true).build());
        Subscription current = retrieveStudySubscription(id);
        if ("canceled".equals(current.getStatus())) return current;
        return studyStripe().subscriptions().cancel(id, com.stripe.param.SubscriptionCancelParams.builder()
                .setProrate(false).setInvoiceNow(false).build(), RequestOptions.builder()
                .setIdempotencyKey("study-pass-end:" + id).build());
    }

    private boolean hasStudyMembership(UserSubscriptionEntity member) {
        return member != null && !"free".equals(member.getTier())
                && Boolean.TRUE.equals(toResult(member).getCanConsumePaidEntitlements());
    }

    /** Lock the owner, then re-read Stripe. Stale/duplicate deliveries cannot reopen
     * a replaced Pass or roll a paid period backwards. Only paid invoices extend access. */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean syncStudyPassSubscription(String subscriptionId, String paidInvoiceId) {
        return syncStudyPassSubscription(subscriptionId, paidInvoiceId, null);
    }

    static final class StudyPaymentCheckRequired extends RuntimeException {
        final String subscriptionId;
        final String invoiceId;
        final String payment;
        StudyPaymentCheckRequired(com.stripe.model.Invoice invoice) {
            subscriptionId = invoice.getSubscription();
            invoiceId = invoice.getId();
            payment = invoice.getPaymentIntent();
        }
    }

    static final class TrialConflictReviewRequired extends RuntimeException {
        TrialConflictReviewRequired(String sessionId) {
            super("Pro Trial conflicts with current benefits: " + sessionId);
        }
    }

    static final class StudyPaymentReviewRequired extends RuntimeException {
        StudyPaymentReviewRequired(String invoiceId) {
            super("Unverified or refunded Study Pass payment for " + invoiceId);
        }
    }

    private void requireStudyPayment(com.stripe.model.Invoice invoice, String checkedPayment) {
        if (!hasText(invoice.getPaymentIntent())) {
            // Only a genuine zero-total invoice can settle without a payment.
            if (checkedPayment == null && Long.valueOf(0L).equals(invoice.getAmountPaid())
                    && Long.valueOf(0L).equals(invoice.getTotal())
                    && !studyPaymentEvents.hasInvoiceRefund(invoice.getId(), null)) return;
            throw new StudyPaymentReviewRequired(invoice.getId());
        }
        if (checkedPayment == null) throw new StudyPaymentCheckRequired(invoice);
        if (!checkedPayment.equals(invoice.getPaymentIntent())
                || !studyPaymentEvents.invoiceDisputes(checkedPayment).isEmpty()
                || studyPaymentEvents.hasInvoiceRefund(invoice.getId(), checkedPayment))
            throw new StudyPaymentReviewRequired(invoice.getId());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean syncStudyPassSubscription(String subscriptionId, String paidInvoiceId, String checkedPaymentIntentId) {
        try {
            Subscription probe = retrieveStudySubscription(subscriptionId);
            if (probe.getMetadata() == null || !"study_pass".equals(probe.getMetadata().get("purchase_type"))) return false;
            String user = probe.getMetadata().get("clerk_user_id");
            if (!hasText(user)) throw new IllegalStateException("Study Pass subscription has no owner");
            userSubscriptionBootstrapService.ensureExists(user);
            UserSubscriptionEntity member = userSubscriptionMapper.selectByUserForUpdate(user);
            if (member == null) throw new IllegalStateException("Study Pass owner lock unavailable");
            Subscription remote = retrieveStudySubscription(subscriptionId);
            if (!subscriptionId.equals(remote.getId()) || !user.equals(remote.getMetadata().get("clerk_user_id"))
                    || !remote.getCustomer().equals(member.getStripeCustomerId())) {
                throw new IllegalStateException("Study Pass subscription owner mismatch");
            }
            StudyPassEntity pass = studyPassMapper.selectOne(new LambdaQueryWrapper<StudyPassEntity>()
                    .eq(StudyPassEntity::getPurchaseKey, remote.getMetadata().get("purchase_key")).last("LIMIT 1 FOR UPDATE"));
            if (pass == null || !user.equals(pass.getClerkUserId())
                    || !pass.getPassCode().equals(remote.getMetadata().get("pass_code"))
                    || (hasText(pass.getStripeSubscriptionId()) && !subscriptionId.equals(pass.getStripeSubscriptionId()))) {
                throw new IllegalStateException("Study Pass purchase reservation missing or mismatched");
            }
            pass.setStripeSubscriptionId(subscriptionId);
            pass.setCancelAtPeriodEnd(Boolean.TRUE.equals(remote.getCancelAtPeriodEnd()));
            com.stripe.model.Invoice invoice = hasText(paidInvoiceId) ? retrieveStudyInvoice(paidInvoiceId) : null;
            if (hasText(paidInvoiceId) && (invoice == null || !paidInvoiceId.equals(invoice.getId())
                    || (hasText(invoice.getCustomer()) && !remote.getCustomer().equals(invoice.getCustomer()))))
                throw new StudyPaymentReviewRequired(paidInvoiceId);
            if (invoice != null && (!Boolean.TRUE.equals(invoice.getPaid()) || !subscriptionId.equals(invoice.getSubscription()))) {
                throw new IllegalStateException("Study Pass invoice is not paid for this subscription");
            }
            // A late first payment from a replaced checkout is refunded, even if
            // subscription.created already marked its reservation superseded.
            if (List.of("superseded", "refunded").contains(pass.getStatus()) || hasStudyMembership(member)) {
                RechargeOrderEntity receipt = invoice == null ? null : recordStudyInvoice(pass, invoice);
                boolean refundFirst = receipt != null && pass.getLastPaidInvoiceId() == null
                        && "completed".equals(receipt.getStatus());
                if (refundFirst) requireStudyPayment(invoice, checkedPaymentIntentId);
                cancelStudyStripe(subscriptionId, false);
                // A fully discounted first invoice has no money to return.
                if (refundFirst && invoice.getAmountPaid() > 0) {
                    String review;
                    try {
                        var refund = refundConflictingStudyInvoice(invoice, subscriptionId);
                        review = CheckoutRefundEvidence.reviewReason(refund, invoice.getPaymentIntent(),
                                invoice.getAmountPaid(),invoice.getCurrency());
                    } catch (StripeException unknown) {
                        review = "checkout_refund_unconfirmed:" + unknown.getClass().getSimpleName();
                    }
                    receipt.setStatus(review == null ? "refunded" : "review_required");
                    receipt.setFailureReason(review == null ? "study_pass_replaced_before_payment" : review);
                    rechargeOrderMapper.updateById(receipt);
                }
                if (!"refunded".equals(pass.getStatus())) pass.setStatus("superseded");
                pass.setExpiresAt(LocalDateTime.now());
                pass.setCancelAtPeriodEnd(true);
                studyPassMapper.updateById(pass);
                return true;
            }
            if (invoice != null) {
                if (!Boolean.TRUE.equals(invoice.getPaid()) || !subscriptionId.equals(invoice.getSubscription())) {
                    throw new IllegalStateException("Study Pass invoice is not a paid invoice for this subscription");
                }
                com.stripe.model.InvoiceLineItem paidLine = invoice.getLines().getData().stream()
                        .filter(line -> "subscription".equals(line.getType()) && !Boolean.TRUE.equals(line.getProration()))
                        .findFirst().orElseThrow(() -> new IllegalStateException("Study Pass invoice has no subscription period"));
                if (paidLine.getPrice() == null || !pass.getStripePriceId().equals(paidLine.getPrice().getId())
                        || paidLine.getPrice().getRecurring() == null
                        || !(pass.getBillingIntervalDays() == null
                            ? "month".equals(paidLine.getPrice().getRecurring().getInterval())
                                && Long.valueOf(1).equals(paidLine.getPrice().getRecurring().getIntervalCount())
                            : Integer.valueOf(30).equals(pass.getBillingIntervalDays())
                                && "day".equals(paidLine.getPrice().getRecurring().getInterval())
                                && Long.valueOf(30).equals(paidLine.getPrice().getRecurring().getIntervalCount()))
                        || !pass.getRenewalCurrency().equalsIgnoreCase(paidLine.getCurrency())
                        || !pass.getRenewalCurrency().equalsIgnoreCase(invoice.getCurrency())
                        || pass.getRenewalPriceCents() != studyPassInvoiceUnitAmount(paidLine.getPrice(), pass.getRenewalCurrency())) {
                    throw new IllegalStateException("Study Pass invoice price mismatch");
                }
                LocalDateTime end = LocalDateTime.ofInstant(Instant.ofEpochSecond(paidLine.getPeriod().getEnd()), ZoneOffset.UTC);
                LocalDateTime start = LocalDateTime.ofInstant(Instant.ofEpochSecond(paidLine.getPeriod().getStart()), ZoneOffset.UTC);
                RechargeOrderEntity receipt = recordStudyInvoice(pass, invoice);
                if ("completed".equals(receipt.getStatus())
                        && !"canceled".equals(remote.getStatus()) && end.isAfter(pass.getExpiresAt())) {
                    requireStudyPayment(invoice, checkedPaymentIntentId);
                    pass.setStartedAt(start);
                    pass.setExpiresAt(end);
                    pass.setLastPaidInvoiceId(invoice.getId());
                    pass.setStripePaymentIntentId(invoice.getPaymentIntent());
                    pass.setStatus("active");
                }
            }
            if ("canceled".equals(remote.getStatus()) || "incomplete_expired".equals(remote.getStatus())) {
                pass.setStatus("canceled");
                pass.setCancelAtPeriodEnd(true);
            }
            pass.setUpdatedAt(LocalDateTime.now());
            studyPassMapper.updateById(pass);
            return true;
        } catch (StripeException e) { throw stripeFailure("Synchronize Study Pass subscription failed", e); }
    }

    /** Invoice Price keeps its default currency; expand options for a non-default contract currency.
     * Compare the contractual unit price, not amount_paid, which can include discounts, tax or balance credit. */
    private int studyPassInvoiceUnitAmount(com.stripe.model.Price price, String currency) throws StripeException {
        if (!currency.equalsIgnoreCase(price.getCurrency())
                && (price.getCurrencyOptions() == null || !price.getCurrencyOptions().containsKey(currency))) {
            price = retrieveStudyPrice(price.getId());
        }
        return BillingPricingService.amountForCurrency(price, currency);
    }

    com.stripe.model.Refund refundConflictingStudyInvoice(com.stripe.model.Invoice invoice, String subscriptionId) throws StripeException {
        if (!Boolean.TRUE.equals(invoice.getPaid()) || !subscriptionId.equals(invoice.getSubscription())
                || !hasText(invoice.getPaymentIntent())) throw new IllegalStateException("Cannot refund conflicting Study Pass invoice");
        return studyStripe().refunds().create(com.stripe.param.RefundCreateParams.builder()
                .setPaymentIntent(invoice.getPaymentIntent()).build(), RequestOptions.builder()
                .setIdempotencyKey("study-pass-conflict:" + invoice.getId()).build());
    }

    private RechargeOrderEntity recordStudyInvoice(StudyPassEntity pass, com.stripe.model.Invoice invoice) {
        RechargeOrderEntity receipt = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripeInvoiceId, invoice.getId()).last("LIMIT 1 FOR UPDATE"));
        if (receipt != null) {
            if (!"study_pass".equals(receipt.getOrderType()) || !pass.getClerkUserId().equals(receipt.getClerkUserId())
                    || !pass.getStripeSubscriptionId().equals(receipt.getStripeSubscriptionId())
                    || (hasText(receipt.getStripePaymentIntentId()) && hasText(invoice.getPaymentIntent())
                        && !receipt.getStripePaymentIntentId().equals(invoice.getPaymentIntent())))
                throw new IllegalStateException("Study Pass invoice receipt mismatch");
            if (!hasText(receipt.getStripePaymentIntentId()) && hasText(invoice.getPaymentIntent())) {
                receipt.setStripePaymentIntentId(invoice.getPaymentIntent());
                rechargeOrderMapper.updateById(receipt);
            }
            return receipt;
        }
        if (pass.getLastPaidInvoiceId() == null && pass.getOrderId() != null) {
            receipt = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getId, pass.getOrderId()).last("LIMIT 1 FOR UPDATE"));
            if (receipt != null && hasText(receipt.getStripeInvoiceId()) && !invoice.getId().equals(receipt.getStripeInvoiceId())) receipt = null;
        }
        if (receipt != null) {
            if (!"study_pass".equals(receipt.getOrderType()) || !pass.getClerkUserId().equals(receipt.getClerkUserId())
                    || !pass.getPassCode().equals(receipt.getPackageCode())
                    || (hasText(receipt.getStripeSubscriptionId()) && !pass.getStripeSubscriptionId().equals(receipt.getStripeSubscriptionId()))
                    || (hasText(receipt.getStripePaymentIntentId()) && !receipt.getStripePaymentIntentId().equals(invoice.getPaymentIntent())))
                throw new IllegalStateException("Study Pass order binding mismatch");
            if (!OPEN_CHECKOUT_STATES.contains(receipt.getStatus()) && !"failed".equals(receipt.getStatus())
                    && !"checkout_expired".equals(receipt.getStatus())) return receipt;
        }
        boolean fresh = receipt == null;
        if (fresh) { receipt = new RechargeOrderEntity(); receipt.setOrderNo("SP" + UUID.randomUUID().toString().replace("-", "")); }
        receipt.setClerkUserId(pass.getClerkUserId());
        receipt.setOrderType("study_pass"); receipt.setFeatureCode("study_pass"); receipt.setPackageCode(pass.getPassCode());
        receipt.setStripeSubscriptionId(pass.getStripeSubscriptionId()); receipt.setStripeInvoiceId(invoice.getId());
        receipt.setStripePaymentIntentId(invoice.getPaymentIntent());
        receipt.setPriceCents(Math.toIntExact(invoice.getAmountPaid())); receipt.setCurrency(invoice.getCurrency());
        receipt.setQuotaAmount(0L); receipt.setStatus("completed");
        receipt.setPaidAt(LocalDateTime.ofInstant(Instant.ofEpochSecond(invoice.getStatusTransitions().getPaidAt()), ZoneOffset.UTC));
        receipt.setUpdatedAt(LocalDateTime.now());
        if (fresh) { receipt.setCreatedAt(LocalDateTime.now()); rechargeOrderMapper.insert(receipt); }
        else rechargeOrderMapper.updateById(receipt);
        return receipt;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public StudyPassAccount cancelStudyPassAtPeriodEnd(String user) {
        UserSubscriptionEntity owner = userSubscriptionMapper.selectByUserForUpdate(user);
        StudyPassEntity pass = findLatestStudyPass(user, true);
        if (owner == null || pass == null || !hasText(pass.getStripeSubscriptionId())
                || List.of("superseded", "refunded", "canceled").contains(pass.getStatus())) {
            throw new BillingDomainException("SUBSCRIPTION_NOT_FOUND", "No manageable Study Pass subscription");
        }
        try {
            Subscription remote = retrieveStudySubscription(pass.getStripeSubscriptionId());
            if (remote.getMetadata() == null || !"study_pass".equals(remote.getMetadata().get("purchase_type"))
                    || !pass.getPurchaseKey().equals(remote.getMetadata().get("purchase_key"))
                    || !user.equals(remote.getMetadata().get("clerk_user_id")) || !owner.getStripeCustomerId().equals(remote.getCustomer())) {
                throw new IllegalStateException("Study Pass subscription owner mismatch");
            }
            if (!Boolean.TRUE.equals(remote.getCancelAtPeriodEnd()) && !"canceled".equals(remote.getStatus())) {
                remote = cancelStudyStripe(remote.getId(), true);
            }
            pass.setCancelAtPeriodEnd(true);
            if ("canceled".equals(remote.getStatus())) pass.setStatus("canceled");
            pass.setUpdatedAt(LocalDateTime.now());
            studyPassMapper.updateById(pass);
            return buildStudyPassAccount(user, LocalDateTime.now());
        } catch (StripeException e) { throw stripeFailure("Cancel Study Pass renewal failed", e); }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void supersedeStudyPasses(String user) {
        if (userSubscriptionMapper.selectByUserForUpdate(user) == null) throw new IllegalStateException("Study Pass owner lock unavailable");
        List<StudyPassEntity> passes = studyPassMapper.selectList(new LambdaQueryWrapper<StudyPassEntity>()
                .eq(StudyPassEntity::getClerkUserId, user).in(StudyPassEntity::getStatus, List.of("active", "pending")).last("FOR UPDATE"));
        for (StudyPassEntity pass : passes) {
            try {
                if (hasText(pass.getStripeSubscriptionId())) cancelStudyStripe(pass.getStripeSubscriptionId(), false);
                else if ("pending".equals(pass.getStatus()) && hasText(pass.getStripeCheckoutSessionId())) {
                    Session session = retrieveStripeCheckoutSession(pass.getStripeCheckoutSessionId());
                    if ("open".equals(session.getStatus())) expireStripeCheckoutSession(session);
                    else if (hasText(session.getSubscription())) {
                        pass.setStripeSubscriptionId(session.getSubscription());
                        cancelStudyStripe(session.getSubscription(), false);
                    }
                }
            } catch (StripeException e) { throw stripeFailure("End Study Pass after membership purchase failed", e); }
            pass.setStatus("superseded"); pass.setCancelAtPeriodEnd(true); pass.setExpiresAt(LocalDateTime.now());
            pass.setUpdatedAt(LocalDateTime.now()); studyPassMapper.updateById(pass);
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void revokeStudyPassPayment(String paymentIntentId) {
        RechargeOrderEntity order = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripePaymentIntentId, paymentIntentId).eq(RechargeOrderEntity::getOrderType, "study_pass").last("LIMIT 1"));
        if (order == null) throw new IllegalStateException("Study Pass refund order missing");
        userSubscriptionMapper.selectByUserForUpdate(order.getClerkUserId());
        StudyPassEntity pass = hasText(order.getStripeSubscriptionId())
                ? studyPassMapper.selectOne(new LambdaQueryWrapper<StudyPassEntity>().eq(StudyPassEntity::getStripeSubscriptionId, order.getStripeSubscriptionId()).last("LIMIT 1 FOR UPDATE"))
                : studyPassMapper.selectOne(new LambdaQueryWrapper<StudyPassEntity>().eq(StudyPassEntity::getOrderId, order.getId()).last("LIMIT 1 FOR UPDATE"));
        // Refunding a historical period does not revoke a newer paid period.
        if (pass == null || (hasText(pass.getLastPaidInvoiceId()) && !pass.getLastPaidInvoiceId().equals(order.getStripeInvoiceId()))) return;
        try { if (hasText(pass.getStripeSubscriptionId())) cancelStudyStripe(pass.getStripeSubscriptionId(), false); }
        catch (StripeException e) { throw stripeFailure("Cancel refunded Study Pass failed", e); }
        pass.setStatus("refunded"); pass.setCancelAtPeriodEnd(true); pass.setExpiresAt(LocalDateTime.now()); studyPassMapper.updateById(pass);
    }

    private StudyPassProductEntity requireStudyPassProduct(String passCode) {
        StudyPassProductEntity product = studyPassProductMapper.selectOne(
                new LambdaQueryWrapper<StudyPassProductEntity>()
                        .eq(StudyPassProductEntity::getPassCode, passCode)
                        .eq(StudyPassProductEntity::getIsActive, true)
                        .last("LIMIT 1"));
        if (product == null) {
            throw new BillingDomainException("STUDY_PASS_NOT_SELLABLE", "Study Pass is not available");
        }
        if (product.getStripePriceId() == null || product.getStripePriceId().isBlank()) {
            throw new BillingDomainException(
                    "STUDY_PASS_PRICE_NOT_CONFIGURED",
                    "Study Pass has no Stripe price configured");
        }
        return product;
    }

    /** 未过期且状态为 active 的通行证；同一用户至多一条。 */
    private StudyPassEntity findActiveStudyPass(String clerkUserId, LocalDateTime now) {
        return studyPassMapper.selectOne(
                new LambdaQueryWrapper<StudyPassEntity>()
                        .eq(StudyPassEntity::getClerkUserId, clerkUserId)
                        .eq(StudyPassEntity::getStatus, "active")
                        .gt(StudyPassEntity::getExpiresAt, now)
                        .orderByDesc(StudyPassEntity::getExpiresAt)
                        .last("LIMIT 1"));
    }

    /** 最近一次购买记录，含已过期，用于展示到期日与"能否再次购买"。 */
    private StudyPassEntity findLatestStudyPass(String clerkUserId) {
        return findLatestStudyPass(clerkUserId, false);
    }

    private StudyPassEntity findLatestStudyPass(String clerkUserId, boolean lock) {
        return studyPassMapper.selectOne(
                new LambdaQueryWrapper<StudyPassEntity>()
                        .eq(StudyPassEntity::getClerkUserId, clerkUserId)
                        .orderByDesc(StudyPassEntity::getId)
                        .last(lock ? "LIMIT 1 FOR UPDATE" : "LIMIT 1"));
    }

    /**
     * 构造通行证明细。从未购买过的用户返回 null，前端据此完全不展示通行证区域；
     * 已过期的用户返回 active=false 且 purchasable=true。
     */
    private StudyPassAccount buildStudyPassAccount(String clerkUserId, LocalDateTime now) {
        StudyPassEntity active = findActiveStudyPass(clerkUserId, now);
        StudyPassEntity pass = active != null ? active : findLatestStudyPass(clerkUserId);
        if (pass == null) return null;
        boolean recurring = hasText(pass.getPurchaseKey()) || hasText(pass.getStripeSubscriptionId());
        boolean managed = hasText(pass.getStripeSubscriptionId())
                && !List.of("canceled", "superseded", "refunded").contains(pass.getStatus());
        // Paid subscription periods are stored as UTC by syncStudyPassSubscription.
        // The API serializer expects application time. Replaced/refunded passes have local cutoffs.
        String periodZone = hasText(pass.getStripeSubscriptionId()) && hasText(pass.getLastPaidInvoiceId())
                && ("active".equals(pass.getStatus()) || "canceled".equals(pass.getStatus())) ? "UTC" : null;
        StudyPassAccount account = StudyPassAccount.builder().active(active != null)
                .startedAt(subscriptionApiTime(pass.getStartedAt(), periodZone))
                .expiresAt(subscriptionApiTime(pass.getExpiresAt(), periodZone))
                .upgradeCreditAvailable(false).purchasable(active == null && !managed)
                .billingType(recurring ? "subscription" : "one_time")
                .cancelAtPeriodEnd(Boolean.TRUE.equals(pass.getCancelAtPeriodEnd()))
                .manageable(managed).renewalPriceCents(pass.getRenewalPriceCents())
                .currency(pass.getRenewalCurrency()).billingIntervalDays(pass.getBillingIntervalDays())
                .billingInterval(recurring && pass.getBillingIntervalDays() == null ? "month" : null).build();
        if (hasText(pass.getStripeSubscriptionId())) {
            rolloutService.scheduledChangeFor(clerkUserId, pass.getStripeSubscriptionId())
                    .ifPresent(account::setNextCyclePriceChange);
        }
        return account;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean fulfillStudyPassPayment(
            String clerkUserId,
            String passCode,
            String stripeSessionId,
            String stripePaymentIntentId) {
        userSubscriptionBootstrapService.ensureExists(clerkUserId);
        UserSubscriptionEntity member = userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        if (member == null) throw new IllegalStateException("Study Pass user lock unavailable");
        RechargeOrderEntity order = rechargeOrderMapper.selectOne(
                new LambdaQueryWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getStripeSessionId, stripeSessionId)
                        .eq(RechargeOrderEntity::getOrderType, "study_pass")
                        .last("LIMIT 1 FOR UPDATE"));
        if (order == null || !clerkUserId.equals(order.getClerkUserId())
                || !passCode.equals(order.getPackageCode())) {
            throw new IllegalStateException("Study Pass order snapshot missing or mismatched");
        }
        if ("refunded".equals(order.getStatus()) || "refund_pending".equals(order.getStatus())) return false;
        // 幂等：同一 Checkout session 重复投递不产生第二条通行证。
        if (stripeSessionId != null && !stripeSessionId.isBlank()) {
            Long existing = studyPassMapper.selectCount(
                    new LambdaQueryWrapper<StudyPassEntity>()
                            .eq(StudyPassEntity::getStripeCheckoutSessionId, stripeSessionId));
            if (existing != null && existing > 0) {
                return true;
            }
        }
        if (hasStudyMembership(member) || findActiveStudyPass(clerkUserId, LocalDateTime.now()) != null) {
            order.setStatus("refund_pending");
            rechargeOrderMapper.updateById(order);
            return false;
        }
        // New orders snapshot duration. Legacy orders may read the retained catalog row,
        // but fulfillment never depends on whether that row is still sellable.
        Integer validityDays = null;
        String pricingZone = null;
        String priceVersion = null;
        String pricingCountry = null;
        if (hasText(order.getBizContext())) {
            com.google.gson.JsonObject contextJson =
                    GSON.fromJson(order.getBizContext(), com.google.gson.JsonObject.class);
            validityDays = contextJson.get("validityDays").getAsInt();
            // 旧订单 biz_context 无 zone 字段：保持 NULL = legacy 合同。
            if (contextJson.has("pricing_zone") && !contextJson.get("pricing_zone").isJsonNull()) {
                pricingZone = contextJson.get("pricing_zone").getAsString();
            }
            if (contextJson.has("price_version") && !contextJson.get("price_version").isJsonNull()) {
                priceVersion = contextJson.get("price_version").getAsString();
            }
            if (contextJson.has("pricing_country") && !contextJson.get("pricing_country").isJsonNull()) {
                pricingCountry = contextJson.get("pricing_country").getAsString();
            }
        } else {
            StudyPassProductEntity product = studyPassProductMapper.selectOne(
                    new LambdaQueryWrapper<StudyPassProductEntity>()
                            .eq(StudyPassProductEntity::getPassCode, passCode).last("LIMIT 1"));
            if (product != null) validityDays = product.getValidityDays();
        }
        if (validityDays == null || validityDays <= 0) {
            throw new IllegalStateException("Study Pass duration snapshot missing");
        }

        LocalDateTime now = LocalDateTime.now();
        StudyPassEntity pass = new StudyPassEntity();
        pass.setClerkUserId(clerkUserId);
        pass.setOrderId(order.getId());
        pass.setPassCode(passCode);
        pass.setStatus("active");
        // 每次购买独立计算有效期；即使前一条尚未清理也不累加。
        pass.setStartedAt(now);
        pass.setExpiresAt(now.plusDays(validityDays));
        pass.setStripeCheckoutSessionId(stripeSessionId);
        pass.setStripePaymentIntentId(stripePaymentIntentId);
        pass.setPricingZone(pricingZone);
        pass.setPriceVersion(priceVersion);
        pass.setPricingCountry(pricingCountry);
        pass.setCreatedAt(now);
        pass.setUpdatedAt(now);
        studyPassMapper.insert(pass);
        return true;
    }

    /** Only honors discount metadata on historical, already-created checkouts. New checkouts never issue Pass credits. */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void consumeStudyPassUpgradeCredit(Long studyPassId) {
        if (studyPassId == null) {
            return;
        }
        StudyPassEntity pass = studyPassMapper.selectById(studyPassId);
        if (pass == null || pass.getUpgradeCreditUsedAt() != null) {
            return;
        }
        pass.setUpgradeCreditUsedAt(LocalDateTime.now());
        pass.setUpdatedAt(LocalDateTime.now());
        studyPassMapper.updateById(pass);
    }

    private CheckoutSessionResult createOneTimeProTrialCheckout(
            String clerkUserId,
            String customerEmail,
            String planCode,
            SubscriptionPlanEntity plan,
            UserSubscriptionEntity userSubscription,
            String requestedSuccessUrl,
            String requestedCancelUrl,
            String resumeToken) {
        CheckoutSessionResult reusableCheckout = findReusableInitialCheckout(
                clerkUserId,
                planCode,
                plan,
                resumeToken,
                IntroTrialPlans.ORDER_TYPE_PRO_TRIAL_ONCE, InitialCheckoutMode.CREATE, userSubscription.getStripeCustomerId());
        if (reusableCheckout != null) {
            return reusableCheckout;
        }

        String customerId = ensureStripeCustomer(userSubscription, clerkUserId, customerEmail);
        assertIntroTrialEligible(userSubscription, customerId);
        Session session;
        try {
            session = createStripeCheckoutSession(buildProTrialCheckoutParams(
                    clerkUserId,
                    planCode,
                    plan,
                    requestedSuccessUrl,
                    requestedCancelUrl,
                    resumeToken,
                    customerId));
        } catch (StripeException e) {
            if (!isMissingStripeCustomer(e) || !clearStoredStripeCustomer(userSubscription)) {
                throw stripeFailure("Create Pro Trial Checkout failed", e);
            }
            UserSubscriptionEntity retrySubscription = getOrCreateUserSubscription(clerkUserId);
            String retriedCustomerId = ensureStripeCustomer(retrySubscription, clerkUserId, customerEmail);
            assertIntroTrialEligible(retrySubscription, retriedCustomerId);
            try {
                session = createStripeCheckoutSession(buildProTrialCheckoutParams(
                        clerkUserId,
                        planCode,
                        plan,
                        requestedSuccessUrl,
                        requestedCancelUrl,
                        resumeToken,
                        retriedCustomerId));
            } catch (StripeException retryException) {
                throw stripeFailure("Create Pro Trial Checkout failed", retryException);
            }
        }
        try {
            insertPendingOrder(
                    clerkUserId,
                    IntroTrialPlans.ORDER_TYPE_PRO_TRIAL_ONCE,
                    "subscription",
                    planCode,
                    planCode,
                    null,
                    0L,
                    null,
                    plan.getPriceCents(),
                    plan.getCurrency(),
                    session.getId(),
                    session.getPaymentIntent(),
                    null);
        } catch (RuntimeException e) {
            expireCheckoutAfterPersistenceFailure(session, e);
            throw e;
        }
        return CheckoutSessionResult.builder()
                .checkoutKind("session")
                .sessionId(session.getId())
                .referenceId(session.getId())
                .checkoutUrl(session.getUrl())
                .expiresAt(session.getExpiresAt())
                .resumeToken(resumeToken)
                .quotedAmountCents(plan.getPriceCents())
                .build();
    }

    private SessionCreateParams buildProTrialCheckoutParams(
            String clerkUserId,
            String planCode,
            SubscriptionPlanEntity plan,
            String requestedSuccessUrl,
            String requestedCancelUrl,
            String resumeToken,
            String customerId) {
        Map<String, String> zoneMetadata = zoneMetadata(plan.getStripePriceId());
        SessionCreateParams.PaymentIntentData.Builder paymentIntentDataBuilder =
                SessionCreateParams.PaymentIntentData.builder()
                        .putMetadata("purchase_type", IntroTrialPlans.PURCHASE_TYPE_PRO_TRIAL_ONCE)
                        .putMetadata("pricing_region", pricingService.pricingRegion())
                        .putMetadata("clerk_user_id", clerkUserId)
                        .putMetadata("plan_code", planCode);
        for (Map.Entry<String, String> entry : zoneMetadata.entrySet()) {
            paymentIntentDataBuilder.putMetadata(entry.getKey(), entry.getValue());
        }
        SessionCreateParams.InvoiceCreation.InvoiceData.Builder invoiceDataBuilder =
                SessionCreateParams.InvoiceCreation.InvoiceData.builder()
                        .setDescription("Pro Trial: " + planCode)
                        .putMetadata("purchase_type", IntroTrialPlans.PURCHASE_TYPE_PRO_TRIAL_ONCE)
                        .putMetadata("pricing_region", pricingService.pricingRegion())
                        .putMetadata("clerk_user_id", clerkUserId)
                        .putMetadata("plan_code", planCode);
        for (Map.Entry<String, String> entry : zoneMetadata.entrySet()) {
            invoiceDataBuilder.putMetadata(entry.getKey(), entry.getValue());
        }
        SessionCreateParams.Builder builder = SessionCreateParams.builder()
                .putMetadata("checkout_attempt_id", UUID.randomUUID().toString())
                .setMode(SessionCreateParams.Mode.PAYMENT)
                .setCurrency(plan.getCurrency())
                .setAllowPromotionCodes(true)
                .setCustomer(customerId)
                .setClientReferenceId(clerkUserId)
                .setSuccessUrl(resolveCheckoutSuccessUrl(requestedSuccessUrl, resumeToken))
                .setCancelUrl(resolveCheckoutCancelUrl(requestedCancelUrl))
                .addLineItem(SessionCreateParams.LineItem.builder()
                        .setPrice(plan.getStripePriceId())
                        .setQuantity(1L)
                        .build())
                .putMetadata("purchase_type", IntroTrialPlans.PURCHASE_TYPE_PRO_TRIAL_ONCE)
                .putMetadata("pricing_region", pricingService.pricingRegion())
                .putMetadata("clerk_user_id", clerkUserId)
                .putMetadata("plan_code", planCode)
                .setPaymentIntentData(paymentIntentDataBuilder.build())
                .setInvoiceCreation(SessionCreateParams.InvoiceCreation.builder()
                        .setEnabled(true)
                        .setInvoiceData(invoiceDataBuilder.build())
                        .build());
        putAllMetadata(builder, zoneMetadata);
        applyCheckoutProductDescription(builder, plan.getStripeProductId(), planCode, plan.getCurrency());
        return builder.build();
    }

    @Override
    public BillingPortalSessionResult createBillingPortalSession(String clerkUserId, String requestedReturnUrl) {
        return createRecoveryAwarePortalSession(clerkUserId, requestedReturnUrl, "manage");
    }

    @Override
    public BillingPortalSessionResult createRecoveryAwarePortalSession(String clerkUserId, String requestedReturnUrl, String requestedPurpose) {
        String purpose = hasText(requestedPurpose) ? requestedPurpose : "manage";
        if (!Set.of("manage", "payment_method_update").contains(purpose))
            throw new BillingDomainException("INVALID_PORTAL_PURPOSE", "Unsupported billing portal purpose");
        UserSubscriptionEntity current = findByUser(clerkUserId);
        if (current == null || !hasText(current.getStripeCustomerId()))
            throw new BillingDomainException("STRIPE_CUSTOMER_NOT_FOUND", "No Stripe billing customer found for user");
        if (current.getPaymentRecoveryId() != null) {
            requireStripeConfigured();
            boolean methodOnly = "payment_method_update".equals(purpose)
                    || paymentRecoveryService.requiresMethodOnlyPortal(clerkUserId, current.getPaymentRecoveryId());
            String configuration = paymentRecoveryProperties == null ? null : methodOnly
                    ? paymentRecoveryProperties.getPortalMethodOnlyConfigurationId()
                    : paymentRecoveryProperties.getPortalManagementConfigurationId();
            verifyRecoveryPortalConfiguration(configuration, methodOnly);
            var builder = com.stripe.param.billingportal.SessionCreateParams.builder()
                    .setCustomer(current.getStripeCustomerId()).setConfiguration(configuration)
                    .setReturnUrl(resolveBillingPortalReturnUrl(requestedReturnUrl));
            if (methodOnly) builder.setFlowData(com.stripe.param.billingportal.SessionCreateParams.FlowData.builder()
                    .setType(com.stripe.param.billingportal.SessionCreateParams.FlowData.Type.PAYMENT_METHOD_UPDATE)
                    .setAfterCompletion(com.stripe.param.billingportal.SessionCreateParams.FlowData.AfterCompletion.builder()
                            .setType(com.stripe.param.billingportal.SessionCreateParams.FlowData.AfterCompletion.Type.REDIRECT)
                            .setRedirect(com.stripe.param.billingportal.SessionCreateParams.FlowData.AfterCompletion.Redirect.builder()
                                    .setReturnUrl(resolveBillingPortalReturnUrl(requestedReturnUrl)).build()).build()).build());
            return paymentRecoveryService.createPortalSession(clerkUserId, current.getPaymentRecoveryId(), purpose, builder.build().toMap());
        }
        if ("payment_method_update".equals(purpose)) {
            requireStripeConfigured();
            String configuration = paymentRecoveryProperties == null ? null : paymentRecoveryProperties.getPortalMethodOnlyConfigurationId();
            verifyRecoveryPortalConfiguration(configuration, true);
            var params = com.stripe.param.billingportal.SessionCreateParams.builder().setCustomer(current.getStripeCustomerId())
                    .setConfiguration(configuration).setReturnUrl(resolveBillingPortalReturnUrl(requestedReturnUrl))
                    .setFlowData(com.stripe.param.billingportal.SessionCreateParams.FlowData.builder()
                            .setType(com.stripe.param.billingportal.SessionCreateParams.FlowData.Type.PAYMENT_METHOD_UPDATE).build()).build();
            try { return BillingPortalSessionResult.builder().url(createStripeBillingPortalSession(params).getUrl()).build(); }
            catch (StripeException error) { throw stripeFailure("Create billing portal session failed", error); }
        }
        return createOrdinaryBillingPortalSession(clerkUserId, requestedReturnUrl);
    }

    private void verifyRecoveryPortalConfiguration(String id, boolean methodOnly) {
        if (!hasText(id)) throw new BillingDomainException("BILLING_INVOICE_NOT_AVAILABLE", "Verified restricted portal configuration is required");
        try {
            var configuration = retrieveStripePortalConfiguration(id);
            var features = configuration == null ? null : configuration.getFeatures();
            boolean safe = configuration != null && id.equals(configuration.getId()) && Boolean.TRUE.equals(configuration.getActive())
                    && Boolean.TRUE.equals(configuration.getLivemode()) == stripeSecretKey.startsWith("sk_live_")
                    && features != null && features.getInvoiceHistory() != null && Boolean.FALSE.equals(features.getInvoiceHistory().getEnabled())
                    && features.getSubscriptionUpdate() != null && Boolean.FALSE.equals(features.getSubscriptionUpdate().getEnabled())
                    && features.getSubscriptionPause() != null && Boolean.FALSE.equals(features.getSubscriptionPause().getEnabled());
            if (methodOnly) safe = safe && features.getPaymentMethodUpdate() != null && Boolean.TRUE.equals(features.getPaymentMethodUpdate().getEnabled())
                    && features.getSubscriptionCancel() != null && Boolean.FALSE.equals(features.getSubscriptionCancel().getEnabled())
                    && features.getCustomerUpdate() != null && Boolean.FALSE.equals(features.getCustomerUpdate().getEnabled());
            if (!safe) throw new BillingDomainException("BILLING_INVOICE_NOT_AVAILABLE", "Restricted portal configuration cannot be verified");
        } catch (StripeException error) {
            throw new BillingDomainException("BILLING_INVOICE_NOT_AVAILABLE", "Restricted portal configuration cannot be verified");
        }
    }

    private BillingPortalSessionResult createOrdinaryBillingPortalSession(String clerkUserId, String requestedReturnUrl) {
        UserSubscriptionEntity current = findByUser(clerkUserId);
        if (current == null || !hasText(current.getStripeCustomerId())) {
            throw new BillingDomainException(
                    "STRIPE_CUSTOMER_NOT_FOUND",
                    "No Stripe billing customer found for user");
        }

        String returnUrl = resolveBillingPortalReturnUrl(requestedReturnUrl);
        if (!isStripeConfigured() && hasText(billingPortalMockUrl)) {
            return BillingPortalSessionResult.builder()
                    .url(resolveMockBillingPortalUrl(returnUrl, current.getStripeCustomerId()))
                    .build();
        }
        requireStripeConfigured();
        if (pricingService.isEnabled()) {
            if (!hasText(billingPortalConfigurationId))
                throw BillingPricingService.unavailable("A billing management-only Portal configuration is required");
            try {
                var configuration = retrieveStripePortalConfiguration(billingPortalConfigurationId);
                if (configuration == null || !billingPortalConfigurationId.equals(configuration.getId())
                        || !Boolean.TRUE.equals(configuration.getActive())
                        || Boolean.TRUE.equals(configuration.getLivemode()) != stripeSecretKey.startsWith("sk_live_")
                        || configuration.getFeatures() == null || configuration.getFeatures().getSubscriptionUpdate() == null
                        || !Boolean.FALSE.equals(configuration.getFeatures().getSubscriptionUpdate().getEnabled()))
                    throw BillingPricingService.unavailable("Portal subscription sales must be disabled");
            } catch (StripeException e) { throw BillingPricingService.unavailable("Portal configuration cannot be verified"); }
        }
        com.stripe.param.billingportal.SessionCreateParams params =
                com.stripe.param.billingportal.SessionCreateParams.builder()
                        .setCustomer(current.getStripeCustomerId())
                        .setConfiguration(hasText(billingPortalConfigurationId) ? billingPortalConfigurationId : null)
                        .setReturnUrl(returnUrl)
                        .build();
        try {
            com.stripe.model.billingportal.Session session = createStripeBillingPortalSession(params);
            return BillingPortalSessionResult.builder()
                    .url(session.getUrl())
                    .build();
        } catch (StripeException e) {
            throw stripeFailure("Create billing portal session failed", e);
        }
    }

    @Override
    public BillingRecordPageResult getBillingRecords(String clerkUserId, String cursor, Integer limit) {
        int pageSize = resolveBillingRecordLimit(limit);
        BillingRecordCursor decodedCursor = decodeBillingRecordCursor(cursor);
        LambdaQueryWrapper<RechargeOrderEntity> query = new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getClerkUserId, clerkUserId)
                .gt(RechargeOrderEntity::getPriceCents, 0);
        applyBillingRecordCursor(query, decodedCursor);

        List<RechargeOrderEntity> orders = rechargeOrderMapper.selectList(query
                .last("ORDER BY "
                        + BILLING_RECORD_EFFECTIVE_TIME_SQL
                        + " DESC, id DESC LIMIT "
                        + (pageSize + 1)));
        boolean hasMore = orders.size() > pageSize;
        List<RechargeOrderEntity> pageOrders = hasMore ? orders.subList(0, pageSize) : orders;
        String nextCursor = hasMore && !pageOrders.isEmpty()
                ? encodeBillingRecordCursor(pageOrders.get(pageOrders.size() - 1))
                : null;

        var candidates = pageOrders.stream()
                .filter(o -> "subscription_replacement".equals(o.getOrderType()) && "pending".equals(o.getStatus()))
                .map(RechargeOrderEntity::getId).filter(Objects::nonNull).toList();
        Set<Long> expired = candidates.isEmpty() ? Set.of() : rechargeOrderMapper.expiredReplacementIds(clerkUserId, candidates);
        return BillingRecordPageResult.builder()
                .items(pageOrders.stream().map(o -> toBillingRecord(o, o.getId() != null && expired.contains(o.getId()))).toList())
                .nextCursor(nextCursor)
                .build();
    }

    private int resolveBillingRecordLimit(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_BILLING_RECORD_LIMIT;
        }
        return Math.min(limit, MAX_BILLING_RECORD_LIMIT);
    }

    private BillingRecordCursor decodeBillingRecordCursor(String cursor) {
        if (!hasText(cursor)) {
            return null;
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String[] parts = decoded.split("\\|", -1);
            if (parts.length != 2 || !hasText(parts[0]) || !hasText(parts[1])) {
                throw new IllegalArgumentException("Invalid billing records cursor");
            }
            LocalDateTime effectiveAt = LocalDateTime.parse(parts[0], BILLING_RECORD_CURSOR_FORMATTER);
            Long id = Long.valueOf(parts[1]);
            if (id <= 0) {
                throw new IllegalArgumentException("Invalid billing records cursor id");
            }
            return new BillingRecordCursor(effectiveAt, id);
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw new BillingDomainException(
                    "INVALID_BILLING_RECORD_CURSOR",
                    "Invalid billing records cursor");
        }
    }

    private void applyBillingRecordCursor(
            LambdaQueryWrapper<RechargeOrderEntity> query,
            BillingRecordCursor cursor) {
        if (cursor == null) {
            return;
        }
        // Cursor predicates mirror the list ordering:
        // effective billing time DESC, id DESC. Effective time is the same
        // fallback timestamp returned to the frontend as paidAt.
        query.apply(
                "("
                        + BILLING_RECORD_EFFECTIVE_TIME_SQL
                        + " < {0} OR ("
                        + BILLING_RECORD_EFFECTIVE_TIME_SQL
                        + " = {0} AND id < {1}))",
                cursor.effectiveAt(),
                cursor.id());
    }

    private String encodeBillingRecordCursor(RechargeOrderEntity order) {
        LocalDateTime effectiveAt = firstNonNull(order.getPaidAt(), order.getCreatedAt(), order.getUpdatedAt());
        if (order.getId() == null || effectiveAt == null) {
            return null;
        }
        String payload = String.join("|",
                BILLING_RECORD_CURSOR_FORMATTER.format(effectiveAt),
                String.valueOf(order.getId()));
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public BillingHostedInvoiceResult createBillingHostedInvoice(String clerkUserId, String recordId) {
        RechargeOrderEntity order = requireOwnedBillingRecord(clerkUserId, recordId);
        String invoiceId = resolveStoredStripeInvoiceId(order);
        if (!hasText(invoiceId) && !hasRealStripeBillingReference(order)) {
            throw new BillingDomainException(
                    "BILLING_INVOICE_NOT_AVAILABLE",
                    "This billing record does not have a Stripe hosted invoice");
        }
        requireStripeConfigured();
        try {
            if (!hasText(invoiceId)) {
                invoiceId = resolveStripeInvoiceIdFromBillingReference(order);
            }
            if (!hasText(invoiceId)) {
                throw new BillingDomainException(
                        "BILLING_INVOICE_NOT_AVAILABLE",
                        "Stripe hosted invoice is not available for this billing record");
            }
            Invoice invoice = retrieveStripeInvoice(invoiceId);
            if (invoice == null || !hasText(invoice.getHostedInvoiceUrl())) {
                throw new BillingDomainException(
                        "BILLING_INVOICE_NOT_AVAILABLE",
                        "Stripe hosted invoice is not available for this billing record");
            }
            return BillingHostedInvoiceResult.builder()
                    .url(invoice.getHostedInvoiceUrl())
                    .build();
        } catch (StripeException e) {
            throw stripeFailure("Retrieve hosted invoice failed", e);
        }
    }

    private BillingRecordResult toBillingRecord(RechargeOrderEntity order, boolean expired) {
        return BillingRecordResult.builder()
                .id(hasText(order.getOrderNo())
                        ? order.getOrderNo()
                        : String.valueOf(order.getId()))
                // Ingestion can be months after a missing renewal. Never display it as paid today.
                .paidAt(StripeBillingWebhookService.HISTORICAL_RENEWAL_REVIEW.equals(order.getFailureReason())
                        ? order.getPaidAt() : firstNonNull(order.getPaidAt(), order.getCreatedAt(), order.getUpdatedAt()))
                .amountCents(order.getPriceCents() == null ? 0 : order.getPriceCents())
                .currency(normalizeCurrency(order.getCurrency()))
                .status(expired ? "replacement_expired" : order.getStatus())
                .orderType(order.getOrderType())
                .hostedInvoiceAvailable(isHostedInvoiceCandidate(order))
                .build();
    }

    private boolean isHostedInvoiceCandidate(RechargeOrderEntity order) {
        return isSettledBillingStatus(order.getStatus())
                && (resolveStoredStripeInvoiceId(order) != null || hasResolvableHostedInvoiceReference(order));
    }

    private boolean hasResolvableHostedInvoiceReference(RechargeOrderEntity order) {
        if (!hasRealStripeBillingReference(order)) {
            return false;
        }
        String orderType = order.getOrderType() == null ? "" : order.getOrderType().trim().toLowerCase();
        return "subscription_initial".equals(orderType)
                || "subscription_upgrade".equals(orderType)
                || "subscription_upgrade_manual".equals(orderType)
                || "subscription_replacement".equals(orderType)
                || "addon".equals(orderType);
    }

    private boolean isSettledBillingStatus(String status) {
        String normalized = status == null ? "" : status.trim().toLowerCase();
        return "completed".equals(normalized)
                || "paid".equals(normalized)
                || "succeeded".equals(normalized)
                || "success".equals(normalized);
    }

    private RechargeOrderEntity requireOwnedBillingRecord(String clerkUserId, String recordId) {
        String normalizedRecordId = recordId == null ? "" : recordId.trim();
        if (!hasText(normalizedRecordId)) {
            throw new BillingDomainException("BILLING_RECORD_NOT_FOUND", "Billing record not found");
        }
        Long numericId = parseLongOrNull(normalizedRecordId);
        RechargeOrderEntity order = rechargeOrderMapper.selectOne(
                new LambdaQueryWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getClerkUserId, clerkUserId)
                        .gt(RechargeOrderEntity::getPriceCents, 0)
                        .and(wrapper -> {
                            wrapper.eq(RechargeOrderEntity::getOrderNo, normalizedRecordId);
                            if (numericId != null) {
                                wrapper.or().eq(RechargeOrderEntity::getId, numericId);
                            }
                        })
                        .last("LIMIT 1"));
        if (order == null) {
            throw new BillingDomainException("BILLING_RECORD_NOT_FOUND", "Billing record not found");
        }
        return order;
    }

    private String resolveStoredStripeInvoiceId(RechargeOrderEntity order) {
        String invoiceId = order.getStripeInvoiceId();
        return isRealStripeReference(invoiceId) ? invoiceId : null;
    }

    private boolean hasRealStripeBillingReference(RechargeOrderEntity order) {
        return isRealStripeReference(order.getStripeSessionId())
                || isRealStripeReference(order.getStripeSubscriptionId());
    }

    static boolean hasBlockingStripeSubscription(UserSubscriptionEntity current) {
        return current != null && current.getStatus() != null
                && BLOCKING_SUBSCRIPTION_STATUSES.contains(current.getStatus())
                && isRealStripeReference(current.getStripeSubscriptionId());
    }

    private static boolean isRealStripeReference(String value) {
        // manual_sub_ / manual_comp: / manual_cus_ 都是后台手动开通的占位 ID，不是 Stripe 对象。
        return hasText(value) && !value.startsWith("mock_") && !value.startsWith("manual_");
    }

    private String resolveStripeInvoiceIdFromBillingReference(RechargeOrderEntity order) throws StripeException {
        if (isRealStripeReference(order.getStripeSessionId())) {
            Session session = retrieveStripeCheckoutSession(order.getStripeSessionId());
            String sessionInvoiceId = resolveSessionInvoiceId(session);
            if (hasText(sessionInvoiceId)) {
                return sessionInvoiceId;
            }
            if (session != null && isRealStripeReference(session.getSubscription())) {
                String latestInvoiceId = resolveSubscriptionLatestInvoiceId(session.getSubscription());
                if (hasText(latestInvoiceId)) {
                    return latestInvoiceId;
                }
            }
        }
        if (isRealStripeReference(order.getStripeSubscriptionId())) {
            return resolveSubscriptionLatestInvoiceId(order.getStripeSubscriptionId());
        }
        return null;
    }

    private String resolveSessionInvoiceId(Session session) {
        if (session == null) {
            return null;
        }
        if (hasText(session.getInvoice())) {
            return session.getInvoice();
        }
        Invoice invoice = session.getInvoiceObject();
        return invoice == null ? null : invoice.getId();
    }

    private String resolveSubscriptionLatestInvoiceId(String subscriptionId) throws StripeException {
        Subscription subscription = retrieveStripeSubscription(subscriptionId);
        if (subscription == null) {
            return null;
        }
        if (hasText(subscription.getLatestInvoice())) {
            return subscription.getLatestInvoice();
        }
        Invoice invoice = subscription.getLatestInvoiceObject();
        return invoice == null ? null : invoice.getId();
    }

    private Long parseLongOrNull(String value) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        for (T value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private CheckoutSessionResult createManualUpgradeCheckout(
            String clerkUserId,
            String customerEmail,
            SubscriptionPlanEntity targetPlan,
            UserSubscriptionEntity current,
            String requestedSuccessUrl,
            String requestedCancelUrl,
            String resumeToken) {
        SubscriptionPlanEntity currentPlan = requireCurrentPlan(current);
        String actualCurrency = currencyForMember(clerkUserId);
        currentPlan = pricedPlanForContract(current, currentPlan, false, actualCurrency);
        targetPlan = pricedPlanForContract(current, targetPlan, true, actualCurrency);
        PlanChangeAction action = classifyPlanChange(
                currentPlan.getPlanCode(),
                currentPlan.getTier(),
                currentPlan.getBillingInterval(),
                targetPlan.getPlanCode(),
                targetPlan.getTier(),
                targetPlan.getBillingInterval());
        if (action == PlanChangeAction.UNSUPPORTED) {
            throw new BillingDomainException(
                    "SUBSCRIPTION_STATE_INVALID",
                    "This plan change is not supported");
        }
        if (action != PlanChangeAction.IMMEDIATE_UPGRADE) {
            throw new BillingDomainException("INVALID_DOWNGRADE_TARGET", "Target plan is not an upgrade");
        }

        UpgradeChargeQuote quote = manualUpgradeQuote(clerkUserId, currentPlan, targetPlan, current);
        pricingService.assertConfirmed(upgradePurchaseQuote(clerkUserId, targetPlan, current, quote));
        try {
            Subscription source = retrieveStripeSubscription(current.getStripeSubscriptionId());
            ZoneId zone = BillingPeriodTimes.zoneOrNull(quote.getOldPeriodTimeZone());
            if (source == null || !current.getStripeSubscriptionId().equals(source.getId()) || zone == null
                    || !BillingEntitlementPolicy.allowsPlanRefresh(source.getStatus())
                    || !hasText(current.getStripeCustomerId()) || !current.getStripeCustomerId().equals(source.getCustomer())
                    || !Objects.equals(source.getCurrentPeriodStart(), BillingPeriodTimes.epoch(quote.getOldPeriodStart(), zone))
                    || !Objects.equals(source.getCurrentPeriodEnd(), BillingPeriodTimes.epoch(quote.getOldPeriodEnd(), zone))) {
                throw initialPaymentPending();
            }
            var item = requireSingleSubscriptionItem(source);
            String price = item.getPrice().getId();
            if (!Long.valueOf(1L).equals(item.getQuantity()) || (!price.equals(currentPlan.getStripePriceId())
                    && !zonePricing.skuCodeForPriceId(price).filter(current.getPlanCode()::equals).isPresent())) {
                throw initialPaymentPending();
            }
            upgradeExpiry(quote.getOldPeriodEnd(), zone, Instant.now());
            clearPendingUpgradeStateForRetry(current);
            String customerId = ensureStripeCustomer(current, clerkUserId, customerEmail);
            String orderNo = generateOrderNo();
            // Checkout is not consent to renew. Remember only the cancellation that predates it.
            Long canceledAt = Boolean.TRUE.equals(source.getCancelAtPeriodEnd()) ? source.getCanceledAt() : null;
            SessionCreateParams.PaymentIntentData.Builder paymentIntentDataBuilder =
                    SessionCreateParams.PaymentIntentData.builder()
                            .putMetadata("purchase_type", "subscription_upgrade_manual")
                            .putMetadata("upgrade_order_no", orderNo)
                            .putMetadata("pricing_region", pricingService.pricingRegion())
                            .putMetadata("clerk_user_id", clerkUserId)
                            .putMetadata("current_plan_code", currentPlan.getPlanCode())
                            .putMetadata("target_plan_code", targetPlan.getPlanCode())
                            .putMetadata("current_subscription_id", current.getStripeSubscriptionId());
            for (Map.Entry<String, String> entry : zoneMetadata(targetPlan.getStripePriceId()).entrySet()) {
                paymentIntentDataBuilder.putMetadata(entry.getKey(), entry.getValue());
            }
            SessionCreateParams.PaymentIntentData paymentIntentData = paymentIntentDataBuilder.build();
            SessionCreateParams params = buildManualUpgradeCheckoutParams(
                    customerId,
                    clerkUserId,
                    currentPlan,
                    targetPlan,
                    current,
                    quote,
                    orderNo,
                    requestedSuccessUrl,
                    requestedCancelUrl,
                    resumeToken,
                    paymentIntentData);
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(buildManualUpgradeCheckoutIdempotencyKey(orderNo))
                    .build();
            Session session = createStripeCheckoutSession(params, options);
            try {
                insertPendingUpgradeOrder(orderNo, clerkUserId, currentPlan, targetPlan, current, quote, session, canceledAt);
                markPendingUpgradeCheckout(current, orderNo, session);
            } catch (RuntimeException e) {
                expireCheckoutAfterPersistenceFailure(session, e);
                throw e;
            }

            return CheckoutSessionResult.builder()
                    .checkoutKind("session")
                    .sessionId(session.getId())
                    .referenceId(session.getId())
                    .checkoutUrl(session.getUrl())
                    .expiresAt(session.getExpiresAt())
                    .resumeToken(resumeToken)
                    .quotedAmountCents(quote.getAmountCents())
                    .upgradeChargeType(quote.getChargeType())
                    .targetPlanCode(targetPlan.getPlanCode())
                    .build();
        } catch (StripeException e) {
            throw stripeFailure("Create manual subscription upgrade Checkout failed", e);
        }
    }

    private void expireCheckoutAfterPersistenceFailure(
            Session session,
            RuntimeException persistenceFailure) {
        if (session == null || !hasText(session.getId())) {
            return;
        }
        try {
            expireStripeCheckoutSession(session);
            log.warn(
                    "Expired Stripe Checkout after local billing persistence failure: session={}",
                    session.getId());
        } catch (StripeException | RuntimeException compensationFailure) {
            persistenceFailure.addSuppressed(compensationFailure);
            log.error(
                    "Failed to expire Stripe Checkout after local billing persistence failure: "
                            + "session={}",
                    session.getId(),
                    compensationFailure);
        }
    }

    private UpgradeChargeQuote manualUpgradeQuote(
            String userId, SubscriptionPlanEntity currentPlan,
            SubscriptionPlanEntity targetPlan, UserSubscriptionEntity current) {
        String nonCreditType = UpgradeCreditBasisResolver.nonCreditSourceType(current, currentPlan, targetPlan);
        ZoneId zone = BillingPeriodTimes.zoneOrNull(current.getCurrentPeriodTimeZone());
        UpgradeCreditBasisResolver.Basis basis;
        try {
            if (nonCreditType == null) {
                // The resolver has already read Stripe. Its period is normalized to UTC.
                basis = new UpgradeCreditBasisResolver(rechargeOrderMapper,
                        subscriptionPaymentRecoveryMapper, upgradeCreditGateway())
                        .resolve(userId, current, currentPlan, null);
                zone = BillingPeriodTimes.verifiedZone(current, basis.periodStart().toEpochSecond(ZoneOffset.UTC),
                        basis.periodEnd().toEpochSecond(ZoneOffset.UTC));
            } else {
                // Only legacy rows without a zone need an extra read for a non-credit quote.
                if (!hasText(current.getCurrentPeriodTimeZone()) && hasText(current.getStripeSubscriptionId())) {
                    Subscription remote = retrieveStripeSubscription(current.getStripeSubscriptionId());
                    if (remote != null && current.getStripeSubscriptionId().equals(remote.getId())) {
                        zone = BillingPeriodTimes.verifiedZone(current,
                                remote.getCurrentPeriodStart(), remote.getCurrentPeriodEnd());
                    }
                }
                basis = UpgradeCreditBasisResolver.Basis.zero(nonCreditType, null, currentPlan.getCurrency(),
                        current.getCurrentPeriodStart(), current.getCurrentPeriodEnd());
            }
        } catch (StripeException e) {
            throw new BillingDomainException("UPGRADE_QUOTE_UNAVAILABLE",
                    "The subscription or payment cannot be verified; retry after billing sync", e);
        }
        if (zone == null || current.getCurrentPeriodStart() == null || current.getCurrentPeriodEnd() == null
                || !current.getCurrentPeriodStart().isBefore(current.getCurrentPeriodEnd())) {
            throw new BillingDomainException("UPGRADE_QUOTE_UNAVAILABLE", "Cannot verify subscription period");
        }
        upgradeExpiry(current.getCurrentPeriodEnd(), zone, Instant.now());
        LocalDateTime quotaStart = BillingPeriodTimes.utcQuotaStart(current, zone);
        if (nonCreditType == null && (quotaStart == null || !quotaStart.isBefore(basis.periodEnd()))) {
            throw new BillingDomainException("UPGRADE_QUOTE_UNAVAILABLE", "Cannot verify quota period");
        }
        UpgradeChargeQuote quote = UpgradeChargeCalculator.quoteFromUtc(currentPlan, targetPlan,
                quotaStart, LocalDateTime.ofInstant(current.getCurrentPeriodEnd().atZone(zone).toInstant(), ZoneOffset.UTC),
                LocalDateTime.now(ZoneOffset.UTC), basis.netPaidCents(), basis.sourceInvoiceId(), basis.carriedCreditCents(),
                AnnualQuotaWindow.calendar(current, BillingPeriodTimes.quotaZone(current, zone)));
        return quote.toBuilder()
                .sourceType(basis.sourceType())
                .sourceOrderNo(basis.sourceOrderNo())
                .sourcePaymentIntentId(basis.sourcePaymentIntentId())
                .subscriptionLatestInvoiceId(basis.subscriptionLatestInvoiceId())
                .oldPeriodStart(current.getCurrentPeriodStart())
                .oldPeriodEnd(current.getCurrentPeriodEnd())
                .oldPeriodTimeZone(zone.normalized().equals(ZoneOffset.UTC) ? "UTC" : zone.getId())
                .build();
    }

    private UpgradeCreditBasisResolver.Gateway upgradeCreditGateway() {
        return new UpgradeCreditBasisResolver.Gateway() {
            @Override
            public Subscription retrieveSubscription(String subscriptionId) throws StripeException {
                return retrieveStripeSubscription(subscriptionId);
            }

            @Override
            public Invoice retrieveInvoice(String invoiceId) throws StripeException {
                return retrieveStripeInvoice(invoiceId);
            }

            @Override
            public Charge retrieveCharge(String chargeId) throws StripeException {
                return retrieveStripeCharge(chargeId);
            }

            @Override
            public Session retrieveCheckoutSession(String sessionId) throws StripeException {
                return retrieveStripeCheckoutSession(sessionId);
            }

            @Override
            public PaymentIntent retrievePaymentIntent(String paymentIntentId) throws StripeException {
                return retrieveStripePaymentIntent(paymentIntentId);
            }

            @Override
            public List<Invoice> listCustomerInvoices(String customerId) throws StripeException {
                return listStripeCustomerInvoices(customerId);
            }
        };
    }

    // A past contract can still have a captured payment awaiting fulfillment.
    // Under the account lock use a current read even if pricing opened a MySQL snapshot earlier.
    static void assertMembershipPaymentSettled(RechargeOrderMapper orders, String user, boolean locked) {
        var query = new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getClerkUserId, user)
                .in(RechargeOrderEntity::getOrderType, MEMBERSHIP_PAYMENT_TYPES)
                .in(RechargeOrderEntity::getStatus, UNSETTLED_PAYMENT_STATES)
                .last(locked ? "LIMIT 1 FOR UPDATE" : "LIMIT 1");
        if (orders.selectOne(query) != null) throw unsettledMembershipPayment();
    }

    private static BillingDomainException unsettledMembershipPayment() {
        return new BillingDomainException("SUBSCRIPTION_CHANGE_PENDING",
                "The previous membership payment is still being applied");
    }

    void clearPendingUpgradeStateForRetry(UserSubscriptionEntity current) {
        if (current == null || !hasText(current.getClerkUserId())) {
            return;
        }
        expirePendingMembershipCheckouts(current.getClerkUserId());
        LocalDateTime now = LocalDateTime.now();
        // 待切换的套餐变更（deferred change）与升级 Checkout 是两件事：这里只重置 Checkout 记账，
        // 不能清 pending_plan_code/effective_at——否则用户放弃支付会丢掉已排期的变更。
        if (hasText(current.getPendingUpgradeOrderNo()) || current.getPendingUpgradeExpiresAt() != null) {
            userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                    .eq(UserSubscriptionEntity::getId, current.getId())
                    .set(UserSubscriptionEntity::getPendingUpgradeOrderNo, null)
                    .set(UserSubscriptionEntity::getPendingUpgradeExpiresAt, null)
                    .set(UserSubscriptionEntity::getUpdatedAt, now));
            current.setPendingUpgradeOrderNo(null);
            current.setPendingUpgradeExpiresAt(null);
            current.setUpdatedAt(now);
        }
    }

    // InnoDB's backward scan can wait on the preceding buyer's uncommitted index record,
    // even under READ COMMITTED. Lock forwards, then keep the newest-page-first policy.
    private static List<RechargeOrderEntity> lockCheckoutOrders(RechargeOrderMapper orders,
                                                               LambdaQueryWrapper<RechargeOrderEntity> query) {
        var rows = orders.selectList(query.orderByAsc(RechargeOrderEntity::getId).last("FOR UPDATE"));
        if (rows.size() < 2) return rows;
        var newestFirst = new ArrayList<>(rows);
        java.util.Collections.reverse(newestFirst);
        return newestFirst;
    }

    static List<RechargeOrderEntity> membershipCheckoutOrders(RechargeOrderMapper orders, String clerkUserId, boolean lock) {
        var query = new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getClerkUserId, clerkUserId)
                .and(paths -> paths.nested(first -> first
                        .in(RechargeOrderEntity::getOrderType, "subscription_initial",
                                IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL, IntroTrialPlans.ORDER_TYPE_PRO_TRIAL_ONCE)
                        .in(RechargeOrderEntity::getStatus, "pending", "pending_checkout", "checkout_created",
                                "failed", "payment_failed"))
                        .or(upgrade -> upgrade.in(RechargeOrderEntity::getOrderType,
                                "subscription_upgrade", "subscription_upgrade_manual")
                                .and(state -> state.in(RechargeOrderEntity::getStatus, OPEN_CHECKOUT_STATES)
                                        .or(failed -> failed.in(RechargeOrderEntity::getStatus, "failed", "payment_failed")
                                                .isNotNull(RechargeOrderEntity::getPaidAt))))
                        // An invoice adjustment may move a pending order into review
                        // between the initial eligibility check and this locking read.
                        .or(lock, unsettled -> unsettled.in(RechargeOrderEntity::getOrderType, MEMBERSHIP_PAYMENT_TYPES)
                                .in(RechargeOrderEntity::getStatus, UNSETTLED_PAYMENT_STATES)));
        var rows = lock ? lockCheckoutOrders(orders, query)
                : orders.selectList(query.orderByDesc(RechargeOrderEntity::getId));
        // A failed or open order with payment evidence needs reconciliation even if
        // Checkout reports unpaid. Never resume, expire or replace it on that basis.
        for (var order : rows) {
            if (order.getPaidAt() != null || (lock && UNSETTLED_PAYMENT_STATES.stream()
                    .anyMatch(status -> status.equalsIgnoreCase(order.getStatus())))) {
                throw unsettledMembershipPayment();
            }
        }
        return rows;
    }

    private void expirePendingMembershipCheckouts(String clerkUserId) {
        var pendingOrders = membershipCheckoutOrders(rechargeOrderMapper, clerkUserId, true);
        try {
            List<Session> open = new ArrayList<>();
            for (RechargeOrderEntity order : pendingOrders) {
                if (!hasText(order.getStripeSessionId()) || !clerkUserId.equals(order.getClerkUserId())) {
                    throw initialPaymentPending();
                }
                Session session = retrieveStripeCheckoutSession(order.getStripeSessionId());
                verifyUnpaidCheckout(order, session);
                if ("open".equals(session.getStatus())) open.add(session);
            }
            for (Session session : open) expireAndVerifyUnpaid(session);
            for (var order : pendingOrders) markCheckoutOrderExpired(order.getId(), "superseded_by_new_upgrade");
        } catch (StripeException e) {
            throw stripeFailure("Expire previous upgrade Checkout failed", e);
        }
    }

    private void verifyUnpaidCheckout(RechargeOrderEntity order, Session session) {
        if (session == null || !order.getStripeSessionId().equals(session.getId())
                || !order.getClerkUserId().equals(session.getClientReferenceId())
                || !"unpaid".equals(session.getPaymentStatus())
                || !("open".equals(session.getStatus()) || "expired".equals(session.getStatus()))) {
            throw initialPaymentPending();
        }
    }

    private void expireAndVerifyUnpaid(Session session) throws StripeException {
        String expected = session.getId();
        Session expired = expireStripeCheckoutSession(session);
        if (expired == null || !expected.equals(expired.getId())
                || !"expired".equals(expired.getStatus()) || !"unpaid".equals(expired.getPaymentStatus())) {
            throw initialPaymentPending();
        }
    }

    @Override
    public SubscriptionResult getCurrentSubscription(String clerkUserId) {
        UserSubscriptionEntity entity = findByUser(clerkUserId);
        BillingPlan effectivePlan = getEffectivePlanOrFree(clerkUserId);
        boolean isAdmin = userRepository.findByClerkUserId(clerkUserId)
                .map(user -> Boolean.TRUE.equals(user.getIsAdmin()))
                .orElse(false);
        boolean isQuotaVip = quotaVipAccessService.isQuotaVip(clerkUserId);
        boolean unlimited = isAdmin || isQuotaVip;
        SubscriptionResult result = entity == null ? freeSubscription() : toResult(entity);
        // rollout 已安排下周期换价：展示「下期将按新价续费」（含尚未回填 zone 的旧合同）。
        if (entity != null && hasText(entity.getStripeSubscriptionId())) {
            rolloutService.scheduledChangeFor(clerkUserId, entity.getStripeSubscriptionId())
                    .ifPresent(result::setNextCyclePriceChange);
        }
        result.setIsAdmin(isAdmin);
        result.setIsQuotaVip(isQuotaVip);
        result.setEffectiveMaxFiles(unlimited ? null : effectivePlan.getMaxFiles());
        result.setEffectiveMaxFollowupEdits(unlimited ? null : effectivePlan.getMaxFollowupEdits());
        result.setEffectiveAllowedOutputTypes(unlimited
                ? List.of("writing", "ppt", "coding")
                : parseAllowedOutputTypes(effectivePlan.getAllowedOutputTypes()));
        // Study Pass 只影响阅读放行与展示，不参与上面任何套餐权益的计算。
        StudyPassAccount studyPass = buildStudyPassAccount(clerkUserId, LocalDateTime.now());
        result.setStudyPass(studyPass);
        result.setCanReadStudyLibrary(Boolean.TRUE.equals(result.getCanConsumePaidEntitlements())
                || (studyPass != null && Boolean.TRUE.equals(studyPass.getActive())));
        return result;
    }

    @Override
    public SubscriptionResult cancelAtPeriodEnd(String clerkUserId) {
        return setCancellationPreference(clerkUserId, true, null);
    }

    @Override
    public SubscriptionResult cancelAtPeriodEnd(String user, String expectedSubscriptionId) {
        if (!hasText(expectedSubscriptionId)) throw changedSubscription();
        return setCancellationPreference(user, true, expectedSubscriptionId);
    }

    private static BillingDomainException changedSubscription() {
        return new BillingDomainException("PAYMENT_PROCESSING", "Subscription changed; refresh before continuing");
    }

    @Override
    public SubscriptionResult resumeSubscription(String clerkUserId, String expectedSubscriptionId) {
        // The contract shown when the user opted in cannot be inferred from today's binding.
        if (!hasText(expectedSubscriptionId)) throw changedSubscription();
        var result = setCancellationPreference(clerkUserId, false, expectedSubscriptionId);
        if (result == null || !expectedSubscriptionId.equals(result.getStripeSubscriptionId())
                || !Boolean.FALSE.equals(result.getCancelAtPeriodEnd())
                || (result.getPaymentRecovery() != null && result.getPaymentRecovery().cancellationPending()))
            throw changedSubscription();
        return result;
    }

    private static void verifyResumeTarget(boolean cancel, String expected, Subscription remote) {
        if (!cancel && (remote == null || !expected.equals(remote.getId()))) throw changedSubscription();
    }

    private SubscriptionResult setCancellationPreference(String user, boolean cancel, String expected) {
        requireStripeConfigured();
        UserSubscriptionEntity current = findByUser(user);
        if (expected != null && (current == null || !expected.equals(current.getStripeSubscriptionId()))) {
            throw changedSubscription();
        }
        if (current != null && hasText(current.getStripeSubscriptionId()) && current.getPaymentRecoveryId() != null) {
            Long recoveryId = current.getPaymentRecoveryId();
            var next = paymentRecoveryService.followingRenewal(user, recoveryId);
            if (next != null) {
                verifyResumeTarget(cancel, expected, next.subscription());
                SubscriptionResult ended = cancelAfterPaidRecovery(user, recoveryId, next, cancel, null);
                if (ended != null) return ended;
            }
            // A failed or unsettled bill remains under Recovery's durable cancellation preference.
            if (cancel) paymentRecoveryService.setCancellationPreference(user, recoveryId, true);
            else paymentRecoveryService.resumeRenewal(user, recoveryId, expected);
            var result = getCurrentSubscription(user);
            if (expected != null && result.getStripeSubscriptionId() != null
                    && !expected.equals(result.getStripeSubscriptionId())) throw changedSubscription();
            if (cancel && result.getPaymentRecovery() != null && result.getPaymentRecovery().cancellationPending())
                throw new BillingDomainException("PAYMENT_PROCESSING", "Cancellation requires confirmation");
            return result;
        }
        if (transactionManager == null) return setCancelAtPeriodEnd(user, cancel, expected);
        return new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                .execute(status -> setCancelAtPeriodEnd(user, cancel, expected));
    }

    SubscriptionResult cancelAfterPaidRecovery(String user, Long recoveryId,
            SubscriptionRecoveryStripeGateway.Snapshot next, boolean cancel, String actionKey) {
        return new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(tx -> {
            UserSubscriptionEntity current = requireCurrentSubscription(user);
            if (!cancel && !current.getStripeSubscriptionId().equals(next.subscription().getId()))
                throw changedSubscription();
            if (!recoveryId.equals(current.getPaymentRecoveryId()))
                throw new BillingDomainException("PAYMENT_PROCESSING", "Refresh the current recovery");
            assertRecoveryMutationAllowed(current, true);
            try {
                Subscription live = retrieveStripeSubscription(current.getStripeSubscriptionId());
                if (!cancel) verifyResumeTarget(false, current.getStripeSubscriptionId(), live);
                if (!next.invoice().getId().equals(live.getLatestInvoice()))
                    throw new BillingDomainException("PAYMENT_PROCESSING", "Renewal invoice changed");
                if (actionKey != null) paymentRecoveryService.requireCurrentCancellation(recoveryId, actionKey);
                if (cancel) paymentRecoveryService.releasePaidCycle(current, next);
                if (UnattemptedRenewal.cancelIfDue(this, current, live, cancel)) return toResult(current);
                // Settlement may have won the race. Leave the original Recovery in control.
                tx.setRollbackOnly();
                return null;
            } catch (StripeException e) {
                throw stripeFailure("Verify renewal after recovery failed", e);
            }
        });
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public SubscriptionResult changeSubscription(String clerkUserId, String targetPlanCode) {
        requireStripeConfigured();
        String normalizedTargetPlanCode = normalizePlanCode(targetPlanCode);
        SubscriptionPlanEntity targetPlan = requirePlan(normalizedTargetPlanCode);
        UserSubscriptionEntity current = requireCurrentSubscription(clerkUserId);
        assertRecoveryMutationAllowed(current, true);
        if (normalizedTargetPlanCode.equals(current.getPlanCode())) {
            return toResult(current);
        }
        SubscriptionPlanEntity currentPlan = requireCurrentPlan(current);
        return switch (classifyPlanChange(
                currentPlan.getPlanCode(),
                currentPlan.getTier(),
                currentPlan.getBillingInterval(),
                targetPlan.getPlanCode(),
                targetPlan.getTier(),
                targetPlan.getBillingInterval())) {
            case NOOP -> toResult(current);
            case IMMEDIATE_UPGRADE -> throw new BillingDomainException(
                    "UPGRADE_REQUIRES_CHECKOUT",
                    "Immediate upgrades must use /v1/payment/subscription-checkout");
            case DEFERRED_CHANGE -> downgradeSubscription(clerkUserId, normalizedTargetPlanCode);
            case UNSUPPORTED -> throw new BillingDomainException(
                    "SUBSCRIPTION_STATE_INVALID",
                    "This plan change is not supported");
        };
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public SubscriptionResult downgradeSubscription(String clerkUserId, String targetPlanCode) {
        requireStripeConfigured();
        String normalizedTargetPlanCode = normalizePlanCode(targetPlanCode);
        SubscriptionPlanEntity targetPlan = requirePlan(normalizedTargetPlanCode);
        UserSubscriptionEntity current = requireCurrentSubscription(clerkUserId);
        assertRecoveryMutationAllowed(current, true);
        if (normalizedTargetPlanCode.equals(current.getPlanCode())) {
            return toResult(current);
        }
        SubscriptionPlanEntity currentPlan = requireCurrentPlan(current);
        PlanChangeAction action = classifyPlanChange(
                currentPlan.getPlanCode(),
                currentPlan.getTier(),
                currentPlan.getBillingInterval(),
                targetPlan.getPlanCode(),
                targetPlan.getTier(),
                targetPlan.getBillingInterval());
        if (action == PlanChangeAction.UNSUPPORTED) {
            throw new BillingDomainException("SUBSCRIPTION_STATE_INVALID", "This plan change is not supported");
        }
        if (action == PlanChangeAction.IMMEDIATE_UPGRADE) {
            throw new BillingDomainException("INVALID_DOWNGRADE_TARGET", "Target plan is not a downgrade");
        }
        if (current.getCurrentPeriodEnd() == null) {
            throw new BillingDomainException("SUBSCRIPTION_STATE_INVALID", "Current period end is missing");
        }

        try {
            Subscription stripeSubscription = retrieveStripeSubscription(current.getStripeSubscriptionId());
            String subscriptionCurrency = BillingPricingService.subscriptionCurrency(stripeSubscription);
            // 区价合同按合同区/版本取目标价；legacy 合同自动回落目录价（与旧行为一致）。
            targetPlan = pricedPlanForContract(current, targetPlan, true, subscriptionCurrency);
            if (pricingService.isEnabled() || BillingPricingContext.confirmation() != null) pricingService.assertConfirmed(deferredPurchaseQuote(clerkUserId, targetPlan, current));
            long businessNowEpoch = resolveBusinessNowEpoch(stripeSubscription);
            // Only the requested two-phase schedule may resume renewal. A separate
            // cancel_at_period_end=false would re-enable the old price on a failed write.
            requireStandardRenewalPrice(stripeSubscription);
            var livePrice = requireSingleSubscriptionItem(stripeSubscription).getPrice();
            if (!Objects.equals(currentPlan.getBillingInterval(), livePrice.getRecurring().getInterval())
                    || (!livePrice.getId().equals(currentPlan.getStripePriceId())
                        && zonePricing.skuCodeForPriceId(livePrice.getId()).filter(currentPlan.getPlanCode()::equals).isEmpty())) {
                throw downgradeConflict("source_price_mismatch");
            }
            if (stripeSubscription.getCancelAt() != null
                    && !stripeSubscription.getCancelAt().equals(stripeSubscription.getCurrentPeriodEnd())) {
                throw downgradeConflict("custom_cancellation");
            }
            SubscriptionSchedule schedule = upsertDowngradeSchedule(
                    clerkUserId,
                    current,
                    stripeSubscription,
                    targetPlan,
                    businessNowEpoch);
            LocalDateTime pendingEffectiveAt = fromEpoch(stripeSubscription.getCurrentPeriodEnd());
            LocalDateTime now = LocalDateTime.now();
            userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                    .eq(UserSubscriptionEntity::getId, current.getId())
                    .set(UserSubscriptionEntity::getStripeScheduleId, schedule.getId())
                    .set(UserSubscriptionEntity::getPendingPlanCode, normalizedTargetPlanCode)
                    .set(UserSubscriptionEntity::getCancelAtPeriodEnd, false)
                    .set(UserSubscriptionEntity::getPendingEffectiveAt, pendingEffectiveAt)
                    .set(UserSubscriptionEntity::getUpdatedAt, now));
            current.setStripeScheduleId(schedule.getId());
            current.setPendingPlanCode(normalizedTargetPlanCode);
            current.setCancelAtPeriodEnd(false);
            current.setPendingEffectiveAt(pendingEffectiveAt);
            current.setUpdatedAt(now);
            return toResult(current);
        } catch (StripeException e) {
            throw stripeFailure("Downgrade subscription failed", e);
        }
    }

    @Override
    public BillingPlan getEffectivePlanOrFree(String clerkUserId) {
        UserSubscriptionEntity entity = findByUser(clerkUserId);
        PaymentRecoveryAccess recovery = recoveryAccess(entity);
        if (recovery.locked() || hasExpiredRecoveryPaidCycle(recovery)) return introTrialEnabled ? BillingPlan.lapsedPlan() : BillingPlan.freePlan();
        if (recovery.paidCycleValid()) return toPlan(requireRuntimePlan(recovery.summary().displayPlanCode()));
        if (entity != null
                && entity.getPlanCode() != null
                && ("active".equals(entity.getStatus()) || "trialing".equals(entity.getStatus()))) {
            if (isExpiredOneTimeProTrial(entity)) {
                return introTrialEnabled ? BillingPlan.lapsedPlan() : BillingPlan.freePlan();
            }
            return toPlan(requireRuntimePlan(entity.getPlanCode()));
        }
        // Free hard-cut: unpaid users get zero entitlements (not synthetic Free).
        return introTrialEnabled ? BillingPlan.lapsedPlan() : BillingPlan.freePlan();
    }

    @Override
    public boolean isPaidMember(String clerkUserId) {
        return isPaidMember(findByUser(clerkUserId));
    }

    private boolean isPaidMember(UserSubscriptionEntity entity) {
        if (entity == null) {
            return false;
        }
        PaymentRecoveryAccess recovery = recoveryAccess(entity);
        if (recovery.locked() || hasExpiredRecoveryPaidCycle(recovery)) return false;
        if (recovery.paidCycleValid()) return true;
        if (!"active".equals(entity.getStatus()) && !"trialing".equals(entity.getStatus())) {
            return false;
        }
        if (isExpiredOneTimeProTrial(entity)) {
            return false;
        }
        if (IntroTrialPlans.isOneTimeProTrialPlanCode(entity.getPlanCode())) {
            return true;
        }
        return entity.getStripeSubscriptionId() != null;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void fulfillIntroTrialSubscription(
            String clerkUserId,
            String stripeCustomerId,
            String stripeSubscriptionId) {
        if (!introTrialEnabled || !hasText(clerkUserId) || !hasText(stripeSubscriptionId)) {
            return;
        }
        UserSubscriptionEntity current = userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        if (current == null) {
            current = getOrCreateUserSubscription(clerkUserId);
            current = userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        }
        if (current == null) {
            throw new BillingDomainException("SUBSCRIPTION_NOT_FOUND", "User subscription not found");
        }
        // A delayed initial Checkout cannot schedule a different or already converted subscription.
        if (!stripeSubscriptionId.equals(current.getStripeSubscriptionId())
                || IntroTrialPlans.isOneTimeProTrialPlanCode(current.getPlanCode())
                || IntroTrialPlans.PHASE_STANDARD.equals(current.getSubscriptionPhase())) {
            return;
        }
        markIntroTrialUsed(current, stripeCustomerId);
        // The trial was consumed even if the customer canceled before Checkout arrived.
        if (Boolean.TRUE.equals(current.getCancelAtPeriodEnd())) return;
        ensureIntroTrialConversionSchedule(current, stripeSubscriptionId);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void fulfillProTrialPayment(
            String clerkUserId,
            String stripeCustomerId,
            String stripeSessionId,
            String stripePaymentIntentId,
            String planCode) {
        if (!introTrialEnabled || !hasText(clerkUserId)) {
            return;
        }
        String resolvedPlanCode = firstNonBlank(planCode, IntroTrialPlans.PRO_TRIAL_ONCE_PLAN_CODE);
        if (!IntroTrialPlans.isOneTimeProTrialPlanCode(resolvedPlanCode)) {
            throw new BillingDomainException("INVALID_PLAN", "Not a one-time Pro Trial plan: " + resolvedPlanCode);
        }
        SubscriptionPlanEntity plan = requireRuntimePlan(resolvedPlanCode);
        UserSubscriptionEntity current = userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        if (current == null) {
            current = getOrCreateUserSubscription(clerkUserId);
            current = userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        }
        if (current == null) {
            throw new BillingDomainException("SUBSCRIPTION_NOT_FOUND", "User subscription not found");
        }
        // Idempotent: already on an unexpired Pro Trial window.
        if (IntroTrialPlans.isOneTimeProTrialPlanCode(current.getPlanCode())
                && "active".equalsIgnoreCase(current.getStatus())
                && !isExpiredOneTimeProTrial(current)) {
            markIntroTrialUsed(current, stripeCustomerId);
            return;
        }
        // This retired product can only be delivered late. Never cancel a newer
        // Pass remotely in a transaction that may still roll back for a dispute.
        if (hasBlockingStripeSubscription(current) || current.getPaymentRecoveryId() != null
                || (BillingEntitlementPolicy.allowsPlanRefresh(current.getStatus()) && !"free".equals(current.getTier()))
                || !studyPassMapper.selectList(new LambdaQueryWrapper<StudyPassEntity>()
                .eq(StudyPassEntity::getClerkUserId, clerkUserId)
                .in(StudyPassEntity::getStatus, List.of("active", "pending")).last("FOR UPDATE")).isEmpty())
            throw new TrialConflictReviewRequired(stripeSessionId);
        var grantedAt = java.time.ZonedDateTime.now();
        LocalDateTime now = grantedAt.toLocalDateTime();
        String periodTimeZone = grantedAt.getOffset().getId();
        LocalDateTime periodEnd = now.plusDays(IntroTrialPlans.resolveTrialDays(plan.getTrialDays()));
        markIntroTrialUsed(current, stripeCustomerId);
        userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, current.getId())
                .set(UserSubscriptionEntity::getTier, plan.getTier())
                .set(UserSubscriptionEntity::getPlanCode, plan.getPlanCode())
                .set(UserSubscriptionEntity::getStatus, "active")
                .set(hasText(stripeCustomerId), UserSubscriptionEntity::getStripeCustomerId, stripeCustomerId)
                .set(UserSubscriptionEntity::getStripeSubscriptionId, null)
                .set(UserSubscriptionEntity::getStripeScheduleId, null)
                .set(UserSubscriptionEntity::getCurrentPeriodStart, now)
                .set(UserSubscriptionEntity::getCurrentPeriodEnd, periodEnd)
                .set(UserSubscriptionEntity::getQuotaPeriodStart, now)
                .set(UserSubscriptionEntity::getQuotaPeriodEnd, periodEnd)
                .set(UserSubscriptionEntity::getCurrentPeriodTimeZone, periodTimeZone)
                .set(UserSubscriptionEntity::getQuotaPeriodTimeZone, periodTimeZone)
                .set(UserSubscriptionEntity::getCancelAtPeriodEnd, false)
                .set(UserSubscriptionEntity::getPendingPlanCode, null)
                .set(UserSubscriptionEntity::getPendingEffectiveAt, null)
                .set(UserSubscriptionEntity::getPendingUpgradeOrderNo, null)
                .set(UserSubscriptionEntity::getPendingUpgradeExpiresAt, null)
                .set(UserSubscriptionEntity::getSubscriptionPhase, IntroTrialPlans.PHASE_INTRO)
                .set(UserSubscriptionEntity::getLastSyncedAt, now)
                .set(UserSubscriptionEntity::getUpdatedAt, now));
        String quotaSourceId = firstNonBlank(
                stripePaymentIntentId,
                firstNonBlank(stripeSessionId, resolvedPlanCode));
        planQuotaService.resetFromPaidInvoice(
                clerkUserId,
                quotaSourceId,
                plan.getPlanCode(),
                now.toInstant(ZoneOffset.UTC),
                periodEnd.toInstant(ZoneOffset.UTC),
                firstNonBlank(stripeSessionId, quotaSourceId),
                IntroTrialPlans.ORDER_TYPE_PRO_TRIAL_ONCE);
    }

    private void assertLapsedCheckoutAllowed(
            UserSubscriptionEntity userSubscription,
            SubscriptionPlanEntity plan) {
        if (!introTrialEnabled) {
            return;
        }
        if (isIntroTrialPlan(plan)) {
            return;
        }
        // Unpaid users may buy Plus / Pro directly. Basic is also directly sellable
        // by default (allowDirectPurchaseBasic=true) now that Basic Trial is retired.
        if ("plus".equalsIgnoreCase(plan.getTier()) || "pro".equalsIgnoreCase(plan.getTier())) {
            return;
        }
        if ("basic".equalsIgnoreCase(plan.getTier())) {
            if (allowDirectPurchaseBasic) {
                return;
            }
            throw new BillingDomainException(
                    "BASIC_REQUIRES_TRIAL",
                    "Get 7 days of Verla Pro for $2.99. After 7 days, your selected monthly or annual plan starts automatically at the regular price unless you cancel before the trial ends. Cancel anytime.");
        }
    }

    private void assertSellableIntroTrialPlan(SubscriptionPlanEntity plan) {
        if (isIntroTrialPlan(plan)
                && !IntroTrialPlans.isSellableIntroTrialPlanCode(plan.getPlanCode())) {
            throw new BillingDomainException(
                    "INVALID_PLAN",
                    "Paid trial offer is no longer available: " + plan.getPlanCode());
        }
    }

    private void assertCurrentSubscriptionCannotBuyIntroTrial(
            UserSubscriptionEntity current,
            SubscriptionPlanEntity targetPlan) {
        if (!isIntroTrialPlan(targetPlan) || current == null) {
            return;
        }
        if ("active".equalsIgnoreCase(current.getStatus())
                || "trialing".equalsIgnoreCase(current.getStatus())) {
            throw new BillingDomainException(
                    "SUBSCRIPTION_STATE_INVALID",
                    "Cannot switch an active subscription to a paid trial");
        }
    }

    private void rejectUnsupportedPaidPlanTarget(
            UserSubscriptionEntity current,
            SubscriptionPlanEntity targetPlan) {
        if (!introTrialEnabled) {
            return;
        }
        if (isIntroTrialPlan(targetPlan)) {
            throw new BillingDomainException(
                    "SUBSCRIPTION_STATE_INVALID",
                    "Cannot switch an active subscription to a paid trial");
        }
        // Only a Basic trial targeting Basic is auto-renewal-only. A Pro trial targeting
        // Pro has the manual upgrade path, and higher tiers are upgrades for both.
        if (current != null
                && IntroTrialPlans.isBasicIntroTrialPlanCode(current.getPlanCode())
                && !isIntroTrialPlan(targetPlan)
                && IntroTrialPlans.isBasicPaidTier(targetPlan.getTier())) {
            throw new BillingDomainException(
                    "SUBSCRIPTION_STATE_INVALID",
                    "Paid plan renews automatically after the paid trial");
        }
    }

    private void assertIntroTrialEligible(UserSubscriptionEntity current, String stripeCustomerId) {
        if (current != null && current.getIntroTrialUsedAt() != null) {
            throw new BillingDomainException(
                    "TRIAL_ALREADY_USED",
                    "Pro Trial can only be used once per Stripe customer");
        }
        if (hasPaidIntroTrialOrder(current == null ? null : current.getClerkUserId())) {
            throw new BillingDomainException(
                    "TRIAL_ALREADY_USED",
                    "Pro Trial can only be used once per Stripe customer");
        }
        if (isIntroTrialUsedOnStripeCustomer(stripeCustomerId)) {
            throw new BillingDomainException(
                    "TRIAL_ALREADY_USED",
                    "Pro Trial can only be used once per Stripe customer");
        }
    }

    private boolean hasPaidIntroTrialOrder(String clerkUserId) {
        if (!hasText(clerkUserId)) {
            return false;
        }
        Long count = rechargeOrderMapper.selectCount(
                new LambdaQueryWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getClerkUserId, clerkUserId)
                        .in(RechargeOrderEntity::getOrderType, List.of(
                                IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL,
                                IntroTrialPlans.ORDER_TYPE_PRO_TRIAL_ONCE))
                        .in(RechargeOrderEntity::getStatus, List.of("paid", "completed", "switching")));
        return count != null && count > 0;
    }

    private boolean isIntroTrialUsedOnStripeCustomer(String stripeCustomerId) {
        if (!hasText(stripeCustomerId) || !isRealStripeReference(stripeCustomerId)) {
            return false;
        }
        try {
            Customer customer = retrieveStripeCustomer(stripeCustomerId);
            if (customer.getMetadata() == null) {
                return false;
            }
            return "true".equalsIgnoreCase(
                    customer.getMetadata().get(IntroTrialPlans.STRIPE_CUSTOMER_META_INTRO_TRIAL_USED));
        } catch (StripeException e) {
            if (pricingService.isEnabled()) throw new BillingDomainException("PRICING_NOT_ELIGIBLE", "Trial eligibility cannot be verified", e);
            log.warn("Failed to read Stripe customer intro trial metadata: customer={}", stripeCustomerId, e);
            return false;
        }
    }

    private void markIntroTrialUsed(UserSubscriptionEntity current, String stripeCustomerId) {
        LocalDateTime now = LocalDateTime.now();
        if (current.getIntroTrialUsedAt() == null) {
            userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                    .eq(UserSubscriptionEntity::getId, current.getId())
                    .isNull(UserSubscriptionEntity::getIntroTrialUsedAt)
                    .set(UserSubscriptionEntity::getIntroTrialUsedAt, now)
                    .set(UserSubscriptionEntity::getSubscriptionPhase, IntroTrialPlans.PHASE_INTRO)
                    .set(UserSubscriptionEntity::getUpdatedAt, now));
            current.setIntroTrialUsedAt(now);
            current.setSubscriptionPhase(IntroTrialPlans.PHASE_INTRO);
        }
        String customerId = firstNonBlank(stripeCustomerId, current.getStripeCustomerId());
        if (!hasText(customerId) || !isRealStripeReference(customerId)) {
            return;
        }
        try {
            updateStripeCustomer(retrieveStripeCustomer(customerId), CustomerUpdateParams.builder()
                    .putMetadata(IntroTrialPlans.STRIPE_CUSTOMER_META_INTRO_TRIAL_USED, "true")
                    .build());
        } catch (StripeException e) {
            throw stripeFailure("Mark Stripe customer intro trial used failed", e);
        }
    }

    private void ensureIntroTrialConversionSchedule(
            UserSubscriptionEntity current,
            String stripeSubscriptionId) {
        String conversionPlanCode = resolveConversionPlanCodeForUser(current);
        SubscriptionPlanEntity conversionPlan = requirePlan(conversionPlanCode, true);
        try {
            Subscription stripeSubscription = retrieveStripeSubscription(stripeSubscriptionId);
            conversionPlan = pricedConversionPlanForSchedule(
                    conversionPlan,
                    stripeSubscription,
                    BillingPricingService.subscriptionCurrency(stripeSubscription));
            SubscriptionSchedule schedule;
            String existingScheduleId = firstNonBlank(
                    stripeSubscription.getSchedule(), current.getStripeScheduleId());
            if (hasText(existingScheduleId)) {
                schedule = retrieveReusableSchedule(existingScheduleId);
                if (schedule == null) {
                    // Stale/canceled schedule left on the subscription mirror — recreate.
                    schedule = createStripeSubscriptionSchedule(
                            SubscriptionScheduleCreateParams.builder()
                                    .setFromSubscription(stripeSubscriptionId)
                                    .build(),
                            RequestOptions.builder()
                                    .setIdempotencyKey("intro-trial-schedule:create:" + stripeSubscriptionId)
                                    .build());
                }
            } else {
                schedule = createStripeSubscriptionSchedule(
                        SubscriptionScheduleCreateParams.builder()
                                .setFromSubscription(stripeSubscriptionId)
                                .build(),
                        RequestOptions.builder()
                                .setIdempotencyKey("intro-trial-schedule:create:" + stripeSubscriptionId)
                                .build());
            }
            // Always (re)apply Phase1=trial / Phase2=standard Basic so a wrong earlier
            // update (e.g. pending_plan_code=trial SKU) cannot stick.
            schedule = applyIntroTrialConversionPhases(
                    schedule,
                    stripeSubscription,
                    conversionPlan,
                    current.getClerkUserId(),
                    conversionPlanCode);
            saveIntroSchedule(current, stripeSubscription, schedule, conversionPlanCode);
        } catch (StripeException e) {
            throw stripeFailure("Create intro trial conversion schedule failed", e);
        }
    }

    private void saveIntroSchedule(UserSubscriptionEntity current, Subscription stripeSubscription,
            SubscriptionSchedule schedule, String conversionPlanCode) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime pendingEffectiveAt = fromEpoch(stripeSubscription.getCurrentPeriodEnd());
        userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, current.getId())
                .set(UserSubscriptionEntity::getStripeScheduleId, schedule.getId())
                .set(UserSubscriptionEntity::getPendingPlanCode, conversionPlanCode)
                .set(UserSubscriptionEntity::getPendingEffectiveAt, pendingEffectiveAt)
                .set(UserSubscriptionEntity::getSubscriptionPhase, IntroTrialPlans.PHASE_INTRO)
                .set(UserSubscriptionEntity::getUpdatedAt, now));
        current.setStripeScheduleId(schedule.getId());
        current.setPendingPlanCode(conversionPlanCode);
        current.setPendingEffectiveAt(pendingEffectiveAt);
        current.setSubscriptionPhase(IntroTrialPlans.PHASE_INTRO);
    }

    /**
     * 转正段价格：优先注册表反查 trial Price → 同区同版本 renewal 绑定（spec 要求
     * 转正段用区价 renewal_price_id）；legacy trial 走原目录价重定价。
     */
    private SubscriptionPlanEntity pricedConversionPlanForSchedule(
            SubscriptionPlanEntity conversionPlan,
            Subscription stripeSubscription,
            String contractCurrency) {
        SubscriptionItem item = requireSingleSubscriptionItem(stripeSubscription);
        String trialPriceId = item.getPrice() == null ? null : item.getPrice().getId();
        Optional<ZonePricingSelectionService.PricingSelection> trial =
                zonePricing.selectionByPriceId(trialPriceId, contractCurrency);
        if (trial.isPresent() && trial.get().renewalPriceId() != null) {
            ZonePricingSelectionService.PricingSelection selection = trial.get();
            SubscriptionPlanEntity copy = new SubscriptionPlanEntity();
            org.springframework.beans.BeanUtils.copyProperties(conversionPlan, copy);
            copy.setStripePriceId(selection.renewalPriceId());
            copy.setPriceCents(selection.renewalAmountMinor());
            copy.setCurrency(selection.currency());
            return copy;
        }
        return pricedPlan(conversionPlan, contractCurrency, false);
    }

    private SubscriptionSchedule applyIntroTrialConversionPhases(
            SubscriptionSchedule schedule,
            Subscription stripeSubscription,
            SubscriptionPlanEntity conversionPlan,
            String clerkUserId,
            String conversionPlanCode) throws StripeException {
        SubscriptionItem item = requireSingleSubscriptionItem(stripeSubscription);
        Long currentPhaseStart = currentPhaseStart(schedule, stripeSubscription);
        Long currentPhaseEnd = stripeSubscription.getCurrentPeriodEnd();
        Long quantity = item.getQuantity() == null ? 1L : item.getQuantity();
        String trialPriceId = item.getPrice().getId();
        String conversionPriceId = conversionPlan.getStripePriceId();
        SubscriptionScheduleUpdateParams updateParams = SubscriptionScheduleUpdateParams.builder()
                .setEndBehavior(SubscriptionScheduleUpdateParams.EndBehavior.RELEASE)
                .setProrationBehavior(SubscriptionScheduleUpdateParams.ProrationBehavior.NONE)
                .addPhase(SubscriptionScheduleUpdateParams.Phase.builder()
                        .setCurrency(conversionPlan.getCurrency())
                        .setStartDate(currentPhaseStart)
                        .setEndDate(currentPhaseEnd)
                        .setProrationBehavior(SubscriptionScheduleUpdateParams.Phase.ProrationBehavior.NONE)
                        .addItem(SubscriptionScheduleUpdateParams.Phase.Item.builder()
                                .setPrice(trialPriceId)
                                .setQuantity(quantity)
                                .build())
                        .build())
                .addPhase(SubscriptionScheduleUpdateParams.Phase.builder()
                        .setCurrency(conversionPlan.getCurrency())
                        .setStartDate(currentPhaseEnd)
                        .setProrationBehavior(SubscriptionScheduleUpdateParams.Phase.ProrationBehavior.NONE)
                        .addItem(SubscriptionScheduleUpdateParams.Phase.Item.builder()
                                .setPrice(conversionPriceId)
                                .setQuantity(1L)
                                .build())
                        .build())
                .putMetadata("clerk_user_id", clerkUserId)
                .putMetadata("pending_plan_code", conversionPlanCode)
                .putMetadata("change_type", IntroTrialPlans.SCHEDULE_CHANGE_TYPE_INTRO_CONVERSION)
                .build();
        return updateStripeSubscriptionSchedule(
                schedule,
                updateParams,
                RequestOptions.builder()
                        .setIdempotencyKey("intro-trial-schedule:fix:v2:" + conversionPlan.getCurrency() + ":" + schedule.getId()
                                + ":" + conversionPlanCode + ":" + conversionPriceId + ":" + currentPhaseEnd)
                        .build());
    }

    private boolean isIntroTrialPlan(SubscriptionPlanEntity plan) {
        return plan != null
                && IntroTrialPlans.isIntroTrialPlan(plan.getPlanCode(), plan.getOfferKind());
    }

    private boolean isOneTimeProTrialPlan(SubscriptionPlanEntity plan) {
        return plan != null
                && IntroTrialPlans.isOneTimeProTrialPlan(plan.getPlanCode(), plan.getOfferKind());
    }

    private boolean isExpiredOneTimeProTrial(UserSubscriptionEntity entity) {
        if (entity == null || !IntroTrialPlans.isOneTimeProTrialPlanCode(entity.getPlanCode())) {
            return false;
        }
        LocalDateTime periodEnd = entity.getCurrentPeriodEnd();
        return periodEnd != null && !periodEnd.isAfter(LocalDateTime.now());
    }

    private String resolveConversionPlanCode(SubscriptionPlanEntity trialPlan) {
        String trialPlanCode = trialPlan == null ? null : trialPlan.getPlanCode();
        String fromCatalog = trialPlan == null ? null : trialPlan.getConvertsToPlanCode();
        String resolved = IntroTrialPlans.sanitizeConversionPlanCode(fromCatalog, trialPlanCode);
        if (hasText(resolved) && !IntroTrialPlans.isIntroTrialPlanCode(resolved)) {
            return resolved;
        }
        return IntroTrialPlans.sanitizeConversionPlanCode(introTrialConversionPlanCode, trialPlanCode);
    }

    /**
     * Resolve standard paid plan after paid trial (Basic or Pro). Never trust a
     * pending/trial SKU as the conversion target.
     */
    private String resolveConversionPlanCodeForUser(UserSubscriptionEntity current) {
        String trialPlanCode = current == null ? null : current.getPlanCode();
        if (current != null && hasText(current.getPendingPlanCode())
                && !IntroTrialPlans.isIntroTrialPlanCode(current.getPendingPlanCode())) {
            return current.getPendingPlanCode();
        }
        if (hasText(trialPlanCode)) {
            SubscriptionPlanEntity trialPlan = subscriptionPlanMapper.selectOne(
                    new LambdaQueryWrapper<SubscriptionPlanEntity>()
                            .eq(SubscriptionPlanEntity::getPlanCode, trialPlanCode)
                            .last("LIMIT 1"));
            if (trialPlan != null) {
                return resolveConversionPlanCode(trialPlan);
            }
            return IntroTrialPlans.defaultConversionPlanCode(trialPlanCode);
        }
        return IntroTrialPlans.sanitizeConversionPlanCode(introTrialConversionPlanCode, null);
    }

    private LocalDateTime resolvePeriodEnd(LocalDateTime start, String billingInterval) {
        if ("year".equals(billingInterval)) {
            return start.plusYears(1);
        }
        if ("week".equals(billingInterval)) {
            return start.plusWeeks(1);
        }
        return start.plusMonths(1);
    }

    private SubscriptionResult setCancelAtPeriodEnd(String clerkUserId, boolean cancel, String expected) {
        requireStripeConfigured();
        UserSubscriptionEntity current = requireCurrentSubscription(clerkUserId);
        if (expected != null && !expected.equals(current.getStripeSubscriptionId())) throw changedSubscription();
        if (current.getPaymentRecoveryId() != null)
            throw new BillingDomainException("PAYMENT_PROCESSING", "Refresh the current recovery before changing its cancellation preference");
        assertRecoveryMutationAllowed(current, true);
        try {
            Subscription subscription = retrieveStripeSubscription(current.getStripeSubscriptionId());
            verifyResumeTarget(cancel, expected, subscription);
            String checkedInvoice = subscription.getLatestInvoice();
            var renewal = UnattemptedRenewal.inspect(this, current, subscription, cancel, null);
            if (renewal.ended()) return toResult(current);
            if (!cancel && IntroTrialPlans.isIntroTrialPlanCode(current.getPlanCode())
                    && !IntroTrialPlans.isOneTimeProTrialPlanCode(current.getPlanCode())) {
                return resumeIntroTrial(current, subscription);
            }
            if (!cancel) {
                // Consent to resume the displayed contract never authorizes dropping
                // a newer plan reservation, even on that very same subscription.
                if (hasText(current.getStripeScheduleId()) || hasText(subscription.getSchedule())
                        || hasText(current.getPendingPlanCode()) || current.getPendingEffectiveAt() != null)
                    throw changedSubscription();
                requireStandardRenewalPrice(subscription);
                // Even an already-renewing subscription can have an interrupted cancellation.
                if (renewalTasks != null && checkedInvoice != null)
                    renewalTasks.supersede(clerkUserId, current.getStripeSubscriptionId(), checkedInvoice);
            }
            String scheduleId = firstNonBlank(current.getStripeScheduleId(), subscription.getSchedule());
            boolean shouldClearPendingScheduleState =
                    shouldClearPendingScheduleStateBeforeCancellation(cancel, scheduleId, current);
            if (cancel && scheduleId != null) {
                if (hasText(subscription.getSchedule()) && isWeeklyPrice(subscription)) {
                    secureTrialEndBeforeRelease(current, subscription);
                } else {
                    if (hasText(subscription.getSchedule())) requireStandardRenewalPrice(subscription);
                    releaseScheduleIfReusable(scheduleId);
                }
                subscription = retrieveStripeSubscription(current.getStripeSubscriptionId());
                if (!Objects.equals(checkedInvoice, subscription.getLatestInvoice())) {
                    renewal = UnattemptedRenewal.inspect(this, current, subscription, true, null);
                    if (renewal.ended()) return toResult(current);
                }
                checkedInvoice = subscription.getLatestInvoice();
            }
            if (canSkipCancellationUpdate(subscription.getCancelAtPeriodEnd(), cancel,
                    shouldClearPendingScheduleState ? null : current.getStripeScheduleId(), subscription.getSchedule())) {
                if (shouldClearPendingScheduleState) {
                    clearPendingScheduleState(current, awaitingPlanSettlement(current, subscription));
                }
                if (!Boolean.valueOf(cancel).equals(current.getCancelAtPeriodEnd())) {
                    syncCancellationFields(current, subscription, renewal.invoice());
                }
                if (cancel) finishConfirmedCancellation(current, subscription);
                return toResult(current);
            }
            Subscription updated = updateStripeSubscription(subscription, SubscriptionUpdateParams.builder()
                    .setCancelAtPeriodEnd(cancel)
                    .build());
            verifyResumeTarget(cancel, expected, updated);
            if (updated == null || !Boolean.valueOf(cancel).equals(updated.getCancelAtPeriodEnd())) {
                throw new BillingDomainException("STRIPE_ERROR", "Stripe did not confirm the cancellation preference");
            }
            // Stripe can cross the renewal boundary while the cancellation is in progress.
            if (!Objects.equals(checkedInvoice, updated.getLatestInvoice())) {
                renewal = UnattemptedRenewal.inspect(this, current, updated, cancel, null);
                if (renewal.ended()) return toResult(current);
            }
            if (shouldClearPendingScheduleState) {
                clearPendingScheduleState(current, awaitingPlanSettlement(current, updated));
            }
            syncCancellationFields(current, updated, renewal.invoice());
            if (cancel) finishConfirmedCancellation(current, updated);
            return toResult(current);
        } catch (StripeException e) {
            throw stripeFailure(cancel ? "Cancel subscription failed" : "Resume subscription failed", e);
        }
    }

    private void finishConfirmedCancellation(UserSubscriptionEntity current, Subscription remote) {
        if (renewalTasks != null && remote.getLatestInvoice() != null)
            renewalTasks.finished(current.getClerkUserId(), current.getStripeSubscriptionId(), remote.getLatestInvoice());
    }

    static boolean isWeeklyPrice(Subscription subscription) {
        var items = subscription.getItems();
        return items != null && items.getData() != null && items.getData().stream()
                .anyMatch(item -> item != null && item.getPrice() != null && item.getPrice().getRecurring() != null
                        && "week".equals(item.getPrice().getRecurring().getInterval()));
    }

    static boolean endsWithTrial(Subscription subscription) {
        return subscription.getCancelAt() != null && subscription.getCancelAt().equals(subscription.getCurrentPeriodEnd())
                && isWeeklyPrice(subscription);
    }

    // Releasing a conversion first would leave a renewable weekly subscription if the
    // next request failed. Replace the conversion atomically with a single final phase.
    private void secureTrialEndBeforeRelease(UserSubscriptionEntity current, Subscription sub) throws StripeException {
        String id = sub.getSchedule();
        SubscriptionSchedule schedule = retrieveStripeSubscriptionSchedule(id);
        var params = trialStopParams(current, sub, schedule, resolveBusinessNowEpoch(sub), null);
        if (params != null) {
            schedule = updateStripeSubscriptionSchedule(schedule, params, RequestOptions.builder()
                    .setIdempotencyKey("intro-cancel:" + id + ":" + sub.getCurrentPeriodEnd()).build());
        }
        verifyTrialStop(sub, schedule, retrieveStripeSubscription(sub.getId()));
        releaseStripeSubscriptionSchedule(schedule, SubscriptionScheduleReleaseParams.builder()
                .setPreserveCancelDate(true).build());
    }

    static final String UPGRADE_TRIAL_STOP = "upgrade_trial_stop";

    static SubscriptionScheduleUpdateParams trialStopParams(UserSubscriptionEntity current, Subscription sub,
            SubscriptionSchedule schedule, long now, String upgradeMarker) {
        String id = sub.getSchedule();
        var item = requireSingleSubscriptionItem(sub);
        Long start = sub.getCurrentPeriodStart();
        Long end = sub.getCurrentPeriodEnd();
        var metadata = schedule == null ? null : schedule.getMetadata();
        if (schedule == null || !id.equals(schedule.getId()) || !"active".equals(schedule.getStatus())
                || !current.getStripeSubscriptionId().equals(sub.getId()) || !sub.getId().equals(schedule.getSubscription())
                || start == null || end == null || start >= end || end <= now
                || metadata == null || !current.getClerkUserId().equals(metadata.get("clerk_user_id"))
                || !IntroTrialPlans.SCHEDULE_CHANGE_TYPE_INTRO_CONVERSION.equals(metadata.get("change_type"))
                || schedule.getPhases() == null || schedule.getPhases().isEmpty()
                || schedule.getPhases().size() > 2 || (item.getQuantity() != null && item.getQuantity() != 1L)) {
            throw new BillingDomainException("STRIPE_ERROR", "Cannot confirm trial schedule ownership");
        }
        String currency = BillingPricingService.subscriptionCurrency(sub);
        var expected = new DowngradeSource(start, end, null, currency, item.getPrice().getId(), 1L, schedule);
        if (!"cancel".equals(schedule.getEndBehavior()) || !isUnconfiguredTrialPhase(schedule, expected)) {
            var phase = findSchedulePhase(schedule.getPhases(), start, end);
            if (phase == null || !"release".equals(schedule.getEndBehavior()) || phase.getTrialEnd() != null
                    || schedule.getPhases().size() != 2 || !end.equals(schedule.getPhases().get(1).getStartDate())) {
                throw new BillingDomainException("STRIPE_ERROR", "Cannot confirm current trial phase");
            }
            validateCurrentPhaseShape(phase, expected.priceId(), 1L, currency);
            var phaseParams = SubscriptionScheduleUpdateParams.Phase.builder()
                    .setStartDate(start).setEndDate(end).setCurrency(currency)
                    .setProrationBehavior(SubscriptionScheduleUpdateParams.Phase.ProrationBehavior.NONE)
                    .addItem(SubscriptionScheduleUpdateParams.Phase.Item.builder()
                            .setPrice(expected.priceId()).setQuantity(1L).build());
            var params = SubscriptionScheduleUpdateParams.builder()
                    .setEndBehavior(SubscriptionScheduleUpdateParams.EndBehavior.CANCEL)
                    .putMetadata("clerk_user_id", current.getClerkUserId())
                    .putMetadata("change_type", IntroTrialPlans.SCHEDULE_CHANGE_TYPE_INTRO_CONVERSION)
                    .setProrationBehavior(SubscriptionScheduleUpdateParams.ProrationBehavior.NONE);
            if (upgradeMarker == null) {
                params.putMetadata(INTRO_CANCEL_SCHEDULE, id);
            } else {
                params.putMetadata(UPGRADE_TRIAL_STOP, upgradeMarker);
                phaseParams.putMetadata(UPGRADE_TRIAL_STOP, upgradeMarker);
            }
            return params.addPhase(phaseParams.build()).build();
        }
        return null;
    }

    static void verifyTrialStop(Subscription sub, SubscriptionSchedule schedule, Subscription confirmed) {
        String id = sub.getSchedule();
        Long end = sub.getCurrentPeriodEnd();
        var expected = new DowngradeSource(sub.getCurrentPeriodStart(), end, null,
                BillingPricingService.subscriptionCurrency(sub), requireSingleSubscriptionItem(sub).getPrice().getId(), 1L, schedule);
        if (schedule == null || !id.equals(schedule.getId()) || !sub.getId().equals(schedule.getSubscription())
                || !"active".equals(schedule.getStatus()) || !"cancel".equals(schedule.getEndBehavior())
                || !isUnconfiguredTrialPhase(schedule, expected) || confirmed == null
                || !sub.getId().equals(confirmed.getId()) || !id.equals(confirmed.getSchedule())
                || !end.equals(confirmed.getCancelAt()) || !endsWithTrial(confirmed)
                || !expected.priceId().equals(requireSingleSubscriptionItem(confirmed).getPrice().getId())) {
            throw new BillingDomainException("STRIPE_ERROR", "Trial cancellation date not confirmed");
        }
    }

    private static void requireStandardRenewalPrice(Subscription subscription) {
        if (!BillingPricingService.canResumeWithoutSchedule(subscription)) {
            throw new BillingDomainException("SUBSCRIPTION_STATE_INVALID", "Cannot verify standard renewal price");
        }
    }

    // A subscription trial is a weekly price plus a scheduled conversion. Never enable
    // weekly renewal as an intermediate step, even if schedule creation times out.
    private SubscriptionResult resumeIntroTrial(UserSubscriptionEntity current, Subscription source)
            throws StripeException {
        Long start = source.getCurrentPeriodStart();
        Long end = source.getCurrentPeriodEnd();
        long now = resolveBusinessNowEpoch(source);
        String code = current.getPlanCode();
        SubscriptionPlanEntity trialPlan = requireRuntimePlan(code);
        String target = resolveConversionPlanCode(trialPlan);
        Map<String, String> metadata = source.getMetadata();
        SubscriptionItem item = requireSingleSubscriptionItem(source);
        if (!current.getStripeSubscriptionId().equals(source.getId()) || !"active".equals(source.getStatus())
                || start == null || end == null || start > now || end <= now
                || !start.equals(source.getStartDate()) || end - start != IntroTrialPlans.TRIAL_DAYS * 86400L
                || source.getCancelAtPeriodEnd() == null || (source.getCancelAt() != null && !end.equals(source.getCancelAt()))
                || item.getPrice() == null || !hasText(item.getPrice().getId())
                || (item.getQuantity() != null && item.getQuantity() != 1L)
                || metadata == null || !code.equals(metadata.get("plan_code"))
                || !hasText(target) || !target.equals(metadata.get("conversion_plan_code"))
                || item.getPrice().getRecurring() == null || !"week".equals(item.getPrice().getRecurring().getInterval())
                || (hasText(current.getPendingPlanCode()) && !target.equals(current.getPendingPlanCode()))) {
            throw new BillingDomainException("SUBSCRIPTION_STATE_INVALID", "Original trial contract cannot be confirmed");
        }
        String price = item.getPrice().getId();
        var binding = zonePricing.registryBinding(price);
        if (binding.isPresent() ? !code.equals(binding.get().skuCode()) || !hasText(binding.get().renewalPriceId())
                : !price.equals(trialPlan.getStripePriceId())) {
            throw new BillingDomainException("SUBSCRIPTION_STATE_INVALID", "Trial price does not match");
        }
        var plan = pricedConversionPlanForSchedule(requirePlan(target, true), source,
                BillingPricingService.subscriptionCurrency(source));
        if (price.equals(plan.getStripePriceId()) || (hasText(metadata.get("renewal_price_id"))
                && !plan.getStripePriceId().equals(metadata.get("renewal_price_id")))) {
            throw new BillingDomainException("SUBSCRIPTION_STATE_INVALID", "Trial conversion price does not match");
        }

        if (hasText(source.getSchedule())) {
            // Repeated resume or a successful write followed by a lost local transaction.
            return confirmIntroResume(current, source, plan, source.getSchedule(), ResumeCheck.EXISTING);
        }
        if (!Boolean.TRUE.equals(source.getCancelAtPeriodEnd()) && !endsWithTrial(source)) {
            throw new BillingDomainException("SUBSCRIPTION_STATE_INVALID", "Trial has no cancellation or conversion schedule");
        }

        // Do not reuse the original purchase key: its cached response can be a released schedule.
        var params = SubscriptionScheduleCreateParams.builder().setFromSubscription(source.getId()).build();
        var options = RequestOptions.builder()
                .setIdempotencyKey("intro-resume:" + source.getId() + ":" + UUID.randomUUID()).build();
        SubscriptionSchedule created;
        try {
            created = createStripeSubscriptionSchedule(params, options);
        } catch (com.stripe.exception.ApiConnectionException timeout) {
            // Recover the same object's ID if Stripe created it but the response was lost.
            created = createStripeSubscriptionSchedule(params, options);
        }
        if (created == null || !source.getId().equals(created.getSubscription()) || !"active".equals(created.getStatus())
                || !hasText(created.getId()) || (created.getMetadata() != null && !created.getMetadata().isEmpty())) {
            throw new BillingDomainException("STRIPE_ERROR", "Trial schedule ownership not confirmed");
        }
        // from_subscription cannot include phases or metadata. Record ownership before
        // the phase write so a retry can distinguish this migration from a foreign schedule.
        try {
            var marker = trialResumeMarker(current, source, plan, created.getId());
            var marked = updateStripeSubscriptionSchedule(created,
                    SubscriptionScheduleUpdateParams.builder().putAllMetadata(marker).build(),
                    RequestOptions.builder().setIdempotencyKey("intro-resume:mark:" + created.getId()).build());
            if (marked != null && created.getId().equals(marked.getId()) && marker.equals(marked.getMetadata())
                    && source.getId().equals(marked.getSubscription()) && "active".equals(marked.getStatus())
                    && isUnconfiguredTrialPhase(marked, new DowngradeSource(start, end, null,
                            plan.getCurrency(), price, 1L, marked))) {
                applyIntroTrialConversionPhases(marked, source, plan, current.getClerkUserId(), target);
            }
        } catch (StripeException failure) {
            // An update timeout may have succeeded. Reconcile the exact remote schedule below.
            log.warn("Checking trial conversion after failed update for {}", created.getId(), failure);
        }
        return confirmIntroResume(current, source, plan, created.getId(), ResumeCheck.CREATED);
    }

    private static final String INTRO_CANCEL_SCHEDULE = "intro_cancel_schedule";
    static final String INTRO_RESUME_SCHEDULE = "intro_resume_schedule";

    private Map<String, String> trialResumeMarker(UserSubscriptionEntity current, Subscription source,
            SubscriptionPlanEntity plan, String scheduleId) {
        return Map.of(INTRO_RESUME_SCHEDULE, scheduleId,
                "intro_resume_user", current.getClerkUserId(),
                "intro_resume_target", plan.getStripePriceId(),
                "intro_resume_end", source.getCurrentPeriodEnd().toString());
    }

    private static boolean isUnconfiguredTrialPhase(SubscriptionSchedule schedule, DowngradeSource expected) {
        if (schedule.getPhases() == null || schedule.getPhases().size() != 1) return false;
        var phase = schedule.getPhases().get(0);
        return Objects.equals(expected.phaseStart(), phase.getStartDate()) && Objects.equals(expected.phaseEnd(), phase.getEndDate())
                && phase.getTrialEnd() == null && phase.getItems() != null && phase.getItems().size() == 1
                && expected.priceId().equals(phase.getItems().get(0).getPrice())
                && (phase.getItems().get(0).getQuantity() == null || phase.getItems().get(0).getQuantity() == 1L)
                && (!hasText(phase.getCurrency()) || expected.currency().equalsIgnoreCase(phase.getCurrency()));
    }

    private enum ResumeCheck { EXISTING, CREATED, RETRIED }

    private SubscriptionResult confirmIntroResume(UserSubscriptionEntity current, Subscription source,
            SubscriptionPlanEntity plan, String scheduleId, ResumeCheck check) throws StripeException {
        SubscriptionSchedule schedule = retrieveStripeSubscriptionSchedule(scheduleId);
        Subscription remote = retrieveStripeSubscription(source.getId());
        SubscriptionItem item = requireSingleSubscriptionItem(source);
        var expected = new DowngradeSource(source.getCurrentPeriodStart(), source.getCurrentPeriodEnd(),
                null, plan.getCurrency(), item.getPrice().getId(), 1L, schedule);
        if (schedule == null || remote == null || !source.getId().equals(remote.getId())
                || !scheduleId.equals(remote.getSchedule())
                || !scheduleId.equals(schedule.getId()) || !source.getId().equals(schedule.getSubscription())
                || !"active".equals(schedule.getStatus()) || !"active".equals(remote.getStatus())
                || !source.getCurrentPeriodStart().equals(remote.getCurrentPeriodStart())
                || !source.getCurrentPeriodEnd().equals(remote.getCurrentPeriodEnd())
                || !expected.priceId().equals(requireSingleSubscriptionItem(remote).getPrice().getId())) {
            throw new BillingDomainException("STRIPE_ERROR", "Trial changed during resume");
        }
        boolean unfinished = isUnconfiguredTrialPhase(schedule, expected);
        var marker = trialResumeMarker(current, source, plan, scheduleId);
        boolean owned = marker.equals(schedule.getMetadata());
        boolean conflictingMarker = schedule.getMetadata() != null && marker.entrySet().stream().anyMatch(entry ->
                schedule.getMetadata().containsKey(entry.getKey())
                        && !entry.getValue().equals(schedule.getMetadata().get(entry.getKey())));
        boolean stillCanceled = Boolean.TRUE.equals(remote.getCancelAtPeriodEnd())
                ? remote.getCancelAt() == null || Objects.equals(expected.phaseEnd(), remote.getCancelAt())
                : "cancel".equals(schedule.getEndBehavior()) && Objects.equals(expected.phaseEnd(), remote.getCancelAt());
        if (check == ResumeCheck.EXISTING && unfinished && endsWithTrial(remote)
                && "cancel".equals(schedule.getEndBehavior()) && schedule.getMetadata() != null
                && scheduleId.equals(schedule.getMetadata().get(INTRO_CANCEL_SCHEDULE))
                && current.getClerkUserId().equals(schedule.getMetadata().get("clerk_user_id"))
                && !conflictingMarker) {
            // The cancellation write committed but its response or the release
            // was lost. Preserve the stop date, then use a fresh conversion key.
            return resumeIntroTrial(current, restoreTrialCancellation(remote, schedule));
        }
        if (check == ResumeCheck.EXISTING && unfinished && owned && stillCanceled) {
            // Retry the exact phase update in place. Never release an existing schedule.
            try {
                applyIntroTrialConversionPhases(schedule, remote, plan, current.getClerkUserId(), plan.getPlanCode());
            } catch (StripeException failure) {
                log.warn("Checking retried trial conversion for {}", scheduleId, failure);
            }
            return confirmIntroResume(current, remote, plan, scheduleId, ResumeCheck.RETRIED);
        }
        if (!"release".equals(schedule.getEndBehavior()) || remote.getCancelAt() != null
                || !Boolean.FALSE.equals(remote.getCancelAtPeriodEnd())
                || conflictingMarker || !scheduleMatchesPlanChange(expected, plan)
                || !IntroTrialPlans.SCHEDULE_CHANGE_TYPE_INTRO_CONVERSION.equals(schedule.getMetadata().get("change_type"))) {
            // Only undo our freshly created, unconfigured migration. Never release an
            // unrelated schedule, a newer conversion or a schedule with an unknown outcome.
            if (check == ResumeCheck.CREATED && unfinished
                    && (owned || schedule.getMetadata() == null || schedule.getMetadata().isEmpty())) {
                restoreTrialCancellation(remote, schedule);
            }
            throw new BillingDomainException("STRIPE_ERROR", "Trial conversion schedule not confirmed");
        }
        saveIntroSchedule(current, remote, schedule, plan.getPlanCode());
        syncCancellationFields(current, remote, null);
        return toResult(current);
    }

    private Subscription restoreTrialCancellation(Subscription previous, SubscriptionSchedule schedule) throws StripeException {
        releaseStripeSubscriptionSchedule(schedule, SubscriptionScheduleReleaseParams.builder()
                .setPreserveCancelDate(true).build());
        Subscription remote = retrieveStripeSubscription(previous.getId());
        if (!previous.getId().equals(remote.getId()) || hasText(remote.getSchedule())
                || !"active".equals(remote.getStatus())
                || !previous.getCurrentPeriodEnd().equals(remote.getCurrentPeriodEnd())) {
            throw new BillingDomainException("STRIPE_ERROR", "Trial changed while restoring cancellation");
        }
        if (!Boolean.TRUE.equals(remote.getCancelAtPeriodEnd())) {
            remote = updateStripeSubscription(remote, SubscriptionUpdateParams.builder()
                    .setCancelAtPeriodEnd(true).build());
        }
        if (!Boolean.TRUE.equals(remote.getCancelAtPeriodEnd())
                || !previous.getCurrentPeriodEnd().equals(remote.getCurrentPeriodEnd())) {
            throw new BillingDomainException("STRIPE_ERROR", "Trial cancellation could not be restored");
        }
        return remote;
    }

    static boolean canSkipCancellationUpdate(
            Boolean remoteCancelAtPeriodEnd,
            boolean requestedCancelAtPeriodEnd,
            String localScheduleId,
            String remoteScheduleId) {
        return Boolean.valueOf(requestedCancelAtPeriodEnd).equals(remoteCancelAtPeriodEnd)
                && firstNonBlank(localScheduleId, remoteScheduleId) == null;
    }

    static boolean shouldClearPendingScheduleStateBeforeCancellation(
            boolean cancelAtPeriodEnd,
            String scheduleId,
            UserSubscriptionEntity current) {
        if (scheduleId != null && !scheduleId.isBlank()) {
            return true;
        }
        return cancelAtPeriodEnd
                && current != null
                && ((current.getPendingPlanCode() != null && !current.getPendingPlanCode().isBlank())
                || current.getPendingEffectiveAt() != null);
    }

    private record DowngradeSource(
            long phaseStart,
            long phaseEnd,
            Long trialEnd,
            String currency,
            String priceId,
            long quantity,
            SubscriptionSchedule existingSchedule) {
    }

    protected long resolveBusinessNowEpoch(Subscription subscription) {
        if (subscription != null
                && Stripe.apiKey != null
                && Stripe.apiKey.startsWith("sk_test_")
                && hasText(subscription.getTestClock())) {
            try {
                Long frozen = retrieveTestClockFrozenTime(subscription.getTestClock());
                if (frozen != null) {
                    return frozen;
                }
            } catch (StripeException e) {
                log.warn("Resolve Stripe test clock time failed for downgrade subscription {}",
                        subscription.getId(), e);
            }
        }
        return Instant.now().getEpochSecond();
    }

    Long retrieveTestClockFrozenTime(String testClockId) throws StripeException {
        return TestClock.retrieve(testClockId).getFrozenTime();
    }

    private static BillingDomainException downgradeConflict(String reason) {
        return new BillingDomainException(
                "SUBSCRIPTION_STATE_INVALID",
                "Subscription downgrade requires review: " + reason);
    }

    private DowngradeSource validateDowngradeSource(
            UserSubscriptionEntity current,
            Subscription subscription,
            SubscriptionPlanEntity targetPlan,
            long businessNowEpoch,
            boolean inspectExistingSchedule) throws StripeException {
        if (subscription == null
                || !Objects.equals(subscription.getId(), current.getStripeSubscriptionId())) {
            throw downgradeConflict("remote_subscription_mismatch");
        }
        SubscriptionItem item = requireSingleSubscriptionItem(subscription);
        Long phaseStart = subscription.getCurrentPeriodStart();
        Long phaseEnd = subscription.getCurrentPeriodEnd();
        if (phaseStart == null || phaseEnd == null || phaseStart >= phaseEnd) {
            throw downgradeConflict("current_period_invalid");
        }
        String currency = BillingPricingService.subscriptionCurrency(subscription);
        String priceId = item.getPrice().getId();
        long quantity = item.getQuantity() == null ? 1L : item.getQuantity();

        SubscriptionSchedule existingSchedule = null;
        if (inspectExistingSchedule) {
            String scheduleId = subscription.getSchedule();
            if (hasText(scheduleId)) {
                existingSchedule = retrieveReusableSchedule(scheduleId);
                if (existingSchedule == null || !scheduleId.equals(existingSchedule.getId())
                        || !subscription.getId().equals(existingSchedule.getSubscription())
                        || (existingSchedule.getMetadata() != null && hasText(existingSchedule.getMetadata().get("clerk_user_id"))
                            && !current.getClerkUserId().equals(existingSchedule.getMetadata().get("clerk_user_id")))
                        || !"release".equals(existingSchedule.getEndBehavior())
                        || !Boolean.FALSE.equals(subscription.getCancelAtPeriodEnd()) || subscription.getCancelAt() != null) {
                    throw downgradeConflict("existing_schedule_binding_or_renewal");
                }
            }
        }

        Long preservedTrialEnd;
        if (existingSchedule != null) {
            List<SubscriptionSchedule.Phase> phases = existingSchedule.getPhases();
            if (phases != null && !phases.isEmpty()) {
                SubscriptionSchedule.Phase currentPhase = findSchedulePhase(phases, phaseStart, phaseEnd);
                if (currentPhase == null) {
                    throw downgradeConflict("current_phase_not_found");
                }
                validateCurrentPhaseShape(currentPhase, priceId, quantity, currency);
                ScheduleTrialEndGuard.Resolution trial = ScheduleTrialEndGuard.resolve(
                        businessNowEpoch,
                        subscription.getStatus(),
                        subscription.getTrialEnd(),
                        phaseStart,
                        phaseEnd,
                        currentPhase.getTrialEnd());
                if (trial.conflict()) {
                    throw downgradeConflict(trial.conflictReason());
                }
                preservedTrialEnd = trial.preservedTrialEnd();
                validateFutureDowngradePhases(phases, currentPhase, phaseStart, phaseEnd, targetPlan,
                        currency, businessNowEpoch);
            } else {
                if (existingSchedule.getCurrentPhase() != null) {
                    Long currentStart = existingSchedule.getCurrentPhase().getStartDate();
                    Long currentEnd = existingSchedule.getCurrentPhase().getEndDate();
                    if ((currentStart != null && !currentStart.equals(phaseStart))
                            || (currentEnd != null && !currentEnd.equals(phaseEnd))) {
                        throw downgradeConflict("current_phase_period_mismatch");
                    }
                }
                ScheduleTrialEndGuard.Resolution trial = ScheduleTrialEndGuard.resolve(
                        businessNowEpoch,
                        subscription.getStatus(),
                        subscription.getTrialEnd(),
                        phaseStart,
                        phaseEnd,
                        null);
                if (trial.conflict()) {
                    throw downgradeConflict(trial.conflictReason());
                }
                preservedTrialEnd = trial.preservedTrialEnd();
            }
        } else {
            ScheduleTrialEndGuard.Resolution trial = ScheduleTrialEndGuard.resolve(
                    businessNowEpoch,
                    subscription.getStatus(),
                    subscription.getTrialEnd(),
                    phaseStart,
                    phaseEnd,
                    null);
            if (trial.conflict()) {
                throw downgradeConflict(trial.conflictReason());
            }
            preservedTrialEnd = trial.preservedTrialEnd();
        }
        return new DowngradeSource(
                phaseStart, phaseEnd, preservedTrialEnd, currency, priceId, quantity, existingSchedule);
    }

    private static SubscriptionSchedule.Phase findSchedulePhase(
            List<SubscriptionSchedule.Phase> phases, Long start, Long end) {
        for (SubscriptionSchedule.Phase phase : phases) {
            if (Objects.equals(phase.getStartDate(), start) && Objects.equals(phase.getEndDate(), end)) {
                return phase;
            }
        }
        return null;
    }

    private static void validateCurrentPhaseShape(
            SubscriptionSchedule.Phase phase, String priceId, long quantity, String currency) {
        if (phase.getItems() == null || phase.getItems().size() != 1) {
            throw downgradeConflict("current_phase_items_invalid");
        }
        SubscriptionSchedule.Phase.Item item = phase.getItems().get(0);
        if (!Objects.equals(item.getPrice(), priceId)
                || (item.getQuantity() != null && item.getQuantity() != quantity)) {
            throw downgradeConflict("current_phase_price_mismatch");
        }
        if (hasText(phase.getCurrency()) && !phase.getCurrency().equalsIgnoreCase(currency)) {
            throw downgradeConflict("current_phase_currency_mismatch");
        }
    }

    private void validateFutureDowngradePhases(
            List<SubscriptionSchedule.Phase> phases,
            SubscriptionSchedule.Phase currentPhase,
            long phaseStart,
            long phaseEnd,
            SubscriptionPlanEntity targetPlan,
            String currency,
            long businessNowEpoch) {
        List<SubscriptionSchedule.Phase> future = phases.stream()
                .filter(phase -> phase != currentPhase)
                .filter(phase -> phase.getEndDate() == null || phase.getEndDate() > phaseStart)
                .toList();
        if (future.isEmpty()) {
            return;
        }
        if (future.size() > 1) {
            throw downgradeConflict("multiple_future_phases_conflict");
        }
        SubscriptionSchedule.Phase next = future.get(0);
        if (!Objects.equals(next.getStartDate(), phaseEnd)
                || !validFinalPhaseEnd(next)
                || next.getItems() == null
                || next.getItems().size() != 1
                || !Objects.equals(next.getItems().get(0).getPrice(), targetPlan.getStripePriceId())
                || (next.getItems().get(0).getQuantity() != null
                        && next.getItems().get(0).getQuantity() != 1L)
                || (hasText(next.getCurrency()) && !next.getCurrency().equalsIgnoreCase(currency))) {
            throw downgradeConflict("future_phase_terms_conflict");
        }
        ScheduleTrialEndGuard.Resolution futureTrial = ScheduleTrialEndGuard.resolveExistingPhase(
                businessNowEpoch, next.getStartDate(), next.getEndDate(), next.getTrialEnd());
        if (futureTrial.conflict() || futureTrial.preservedTrialEnd() != null) {
            throw downgradeConflict("future_phase_trial_end_conflict");
        }
    }

    // Only our own completed conversion can be replaced. A future phase or
    // a conflicting current-phase pointer still requires reconciliation.
    private boolean isFinalConvertedPhase(DowngradeSource source, UserSubscriptionEntity current) {
        var schedule = source.existingSchedule();
        var phases = schedule.getPhases();
        var active = schedule.getCurrentPhase();
        var meta = schedule.getMetadata();
        return phases.size() == 2 && active != null && meta != null
                && current.getClerkUserId().equals(meta.get("clerk_user_id"))
                && IntroTrialPlans.SCHEDULE_CHANGE_TYPE_INTRO_CONVERSION.equals(meta.get("change_type"))
                && Objects.equals(current.getPlanCode(), meta.get("pending_plan_code"))
                && Objects.equals(active.getStartDate(), source.phaseStart())
                && Objects.equals(active.getEndDate(), source.phaseEnd())
                && Objects.equals(phases.get(0).getEndDate(), source.phaseStart())
                && Objects.equals(phases.get(1).getStartDate(), source.phaseStart())
                && Objects.equals(phases.get(1).getEndDate(), source.phaseEnd());
    }

    private SubscriptionSchedule upsertDowngradeSchedule(
            String clerkUserId,
            UserSubscriptionEntity current,
            Subscription stripeSubscription,
            SubscriptionPlanEntity targetPlan,
            long businessNowEpoch) throws StripeException {
        // 目标价由调用方按合同区/版本解析，此处不得再用 legacy 目录价覆盖。
        DowngradeSource source = validateDowngradeSource(
                current, stripeSubscription, targetPlan, businessNowEpoch, true);
        if (source.existingSchedule() != null) {
            if (scheduleMatchesPlanChange(source, targetPlan)
                    && "downgrade".equals(source.existingSchedule().getMetadata().get("change_type"))) {
                log.info("Reuse verified downgrade schedule without rewriting: schedule={}, subscription={}, target={}",
                        source.existingSchedule().getId(), stripeSubscription.getId(), targetPlan.getPlanCode());
                return source.existingSchedule();
            }
            boolean locallyTracked = hasText(current.getStripeScheduleId())
                    && source.existingSchedule().getId().equals(current.getStripeScheduleId());
            if (!locallyTracked || (source.existingSchedule().getPhases() != null
                    && source.existingSchedule().getPhases().size() > 1
                    && !isFinalConvertedPhase(source, current))) {
                // 远端存在未在本地登记的 Schedule（可能是上次未知写入只落了单阶段，或元数据不全）：
                // 无法证明可安全释放时阻断，避免释放后重建造成重复写入。
                throw downgradeConflict("existing_schedule_unverified");
            }
        }
        Subscription scheduleSubscription = stripeSubscription;
        if (source.existingSchedule() != null) {
            releaseStripeSubscriptionSchedule(source.existingSchedule(), SubscriptionScheduleReleaseParams.builder()
                    .setPreserveCancelDate(false)
                    .build());
            clearPendingScheduleState(current, false);
            scheduleSubscription = retrieveStripeSubscription(stripeSubscription.getId());
            var afterRelease = validateDowngradeSource(current, scheduleSubscription, targetPlan, businessNowEpoch, false);
            if (!source.priceId().equals(afterRelease.priceId()) || source.phaseStart() != afterRelease.phaseStart()
                    || source.phaseEnd() != afterRelease.phaseEnd() || hasText(scheduleSubscription.getSchedule())
                    || Boolean.TRUE.equals(scheduleSubscription.getCancelAtPeriodEnd()) || scheduleSubscription.getCancelAt() != null) {
                throw downgradeConflict("subscription_changed_during_release");
            }
            source = afterRelease;
        }
        boolean preserveCancellation = Boolean.TRUE.equals(scheduleSubscription.getCancelAtPeriodEnd())
                || scheduleSubscription.getCancelAt() != null;
        // Rebooking after release is a new operation even for the same target
        // and date. Only retries of this create share the key.
        RequestOptions createOptions = RequestOptions.builder()
                .setIdempotencyKey("downgrade-schedule:create:" + scheduleSubscription.getId() + ":" + UUID.randomUUID())
                .build();
        var createParams = buildDowngradeScheduleCreateParams(scheduleSubscription.getId());
        SubscriptionSchedule schedule;
        try {
            schedule = createStripeSubscriptionSchedule(createParams, createOptions);
        } catch (com.stripe.exception.ApiConnectionException timeout) {
            schedule = createStripeSubscriptionSchedule(createParams, createOptions);
        }
        if (schedule == null || !hasText(schedule.getId()) || !"active".equals(schedule.getStatus())
                || !scheduleSubscription.getId().equals(schedule.getSubscription())) {
            throw downgradeConflict("created_schedule_binding");
        }

        SubscriptionItem item = requireSingleSubscriptionItem(scheduleSubscription);
        Long currentPhaseStart = source.phaseStart();
        Long currentPhaseEnd = source.phaseEnd();
        Long preservedTrialEnd = source.trialEnd();
        if (schedule.getPhases() != null && !schedule.getPhases().isEmpty()) {
            SubscriptionSchedule.Phase currentPhase = findSchedulePhase(
                    schedule.getPhases(), currentPhaseStart, currentPhaseEnd);
            if (currentPhase == null) {
                throw downgradeConflict("created_schedule_current_phase_missing");
            }
            if (currentPhase.getStartDate() != null) {
                currentPhaseStart = currentPhase.getStartDate();
            }
            if (currentPhase.getEndDate() != null) {
                currentPhaseEnd = currentPhase.getEndDate();
            }
            ScheduleTrialEndGuard.Resolution trial = ScheduleTrialEndGuard.resolve(
                    businessNowEpoch,
                    scheduleSubscription.getStatus(),
                    scheduleSubscription.getTrialEnd(),
                    currentPhaseStart,
                    currentPhaseEnd,
                    currentPhase.getTrialEnd());
            if (trial.conflict()) {
                throw downgradeConflict(trial.conflictReason());
            }
            preservedTrialEnd = trial.preservedTrialEnd();
        }
        long quantity = item.getQuantity() == null ? 1L : item.getQuantity();
        String currentPriceId = item.getPrice().getId();
        SubscriptionScheduleUpdateParams updateParams = buildDowngradeScheduleUpdateParams(
                clerkUserId,
                targetPlan,
                currentPhaseStart,
                currentPhaseEnd,
                currentPriceId,
                quantity,
                preservedTrialEnd,
                source.currency());
        RequestOptions updateOptions = RequestOptions.builder()
                .setIdempotencyKey("downgrade-schedule:update:v3:" + targetPlan.getCurrency() + ":" + schedule.getId() + ":"
                        + targetPlan.getPlanCode() + ":" + currentPhaseEnd + ":"
                        + (preservedTrialEnd == null ? "none" : preservedTrialEnd))
                .build();
        try {
            updateStripeSubscriptionSchedule(schedule, updateParams, updateOptions);
            SubscriptionSchedule verified = verifyDowngradeApplied(
                    schedule.getId(),
                    scheduleSubscription.getId(),
                    currentPhaseStart,
                    currentPhaseEnd,
                    currentPriceId,
                    quantity,
                    source.currency(),
                    preservedTrialEnd,
                    targetPlan);
            if (verified == null) {
                throw new BillingDomainException(
                        "PAYMENT_PROCESSING",
                        "Subscription downgrade was written but readback verification is pending");
            }
            return verified;
        } catch (StripeException e) {
            if (e instanceof InvalidRequestException) {
                releaseUnconfiguredDowngrade(schedule.getId(), scheduleSubscription.getId(), source, preserveCancellation);
                throw e;
            }
            return recoverDowngradeUpdateAfterUnknownResult(
                    e,
                    schedule,
                    preserveCancellation,
                    scheduleSubscription.getId(),
                    currentPhaseStart,
                    currentPhaseEnd,
                    currentPriceId,
                    quantity,
                    source.currency(),
                    preservedTrialEnd,
                    targetPlan);
        }
    }

    // Stripe computes a finite end even when the request only specifies iterations.
    // Whether the subscription continues is determined by the schedule's end behavior.
    private static boolean validFinalPhaseEnd(SubscriptionSchedule.Phase phase) {
        return phase.getStartDate() != null && phase.getEndDate() != null
                && phase.getEndDate() > phase.getStartDate();
    }

    private boolean scheduleMatchesPlanChange(
            DowngradeSource source, SubscriptionPlanEntity targetPlan) {
        SubscriptionSchedule schedule = source.existingSchedule();
        if (schedule == null || !"active".equals(schedule.getStatus()) || !"release".equals(schedule.getEndBehavior())
                || schedule.getPhases() == null || schedule.getPhases().size() != 2) {
            return false;
        }
        List<SubscriptionSchedule.Phase> phases = schedule.getPhases();
        SubscriptionSchedule.Phase currentPhase = findSchedulePhase(phases, source.phaseStart(), source.phaseEnd());
        if (currentPhase == null) {
            return false;
        }
        SubscriptionSchedule.Phase nextPhase = phases.get(0) == currentPhase ? phases.get(1) : phases.get(0);
        if (!Objects.equals(currentPhase.getTrialEnd(), source.trialEnd())
                || !Objects.equals(currentPhase.getStartDate(), source.phaseStart())
                || !Objects.equals(currentPhase.getEndDate(), source.phaseEnd())
                || currentPhase.getItems() == null
                || currentPhase.getItems().size() != 1
                || !Objects.equals(currentPhase.getItems().get(0).getPrice(), source.priceId())
                || (currentPhase.getItems().get(0).getQuantity() != null
                        && currentPhase.getItems().get(0).getQuantity() != source.quantity())
                || (hasText(currentPhase.getCurrency())
                        && !currentPhase.getCurrency().equalsIgnoreCase(source.currency()))) {
            return false;
        }
        if (!Objects.equals(nextPhase.getStartDate(), source.phaseEnd())
                || !validFinalPhaseEnd(nextPhase)
                || nextPhase.getTrialEnd() != null
                || nextPhase.getItems() == null
                || nextPhase.getItems().size() != 1
                || !Objects.equals(nextPhase.getItems().get(0).getPrice(), targetPlan.getStripePriceId())
                || (nextPhase.getItems().get(0).getQuantity() != null
                        && nextPhase.getItems().get(0).getQuantity() != 1L)
                || (hasText(nextPhase.getCurrency())
                        && !nextPhase.getCurrency().equalsIgnoreCase(targetPlan.getCurrency()))) {
            return false;
        }
        Map<String, String> metadata = schedule.getMetadata();
        return metadata != null
                && targetPlan.getPlanCode().equals(metadata.get("pending_plan_code"));
    }

    private SubscriptionSchedule recoverDowngradeUpdateAfterUnknownResult(
            StripeException originalFailure,
            SubscriptionSchedule schedule,
            boolean preserveCancellation,
            String subscriptionId,
            Long currentPhaseStart,
            Long currentPhaseEnd,
            String currentPriceId,
            long quantity,
            String currency,
            Long preservedTrialEnd,
            SubscriptionPlanEntity targetPlan) {
        SubscriptionSchedule readback;
        try {
            readback = verifyDowngradeApplied(
                    schedule.getId(),
                    subscriptionId,
                    currentPhaseStart,
                    currentPhaseEnd,
                    currentPriceId,
                    quantity,
                    currency,
                    preservedTrialEnd,
                    targetPlan);
        } catch (StripeException | RuntimeException readbackFailure) {
            log.error(
                    "Downgrade schedule update result is unknown; verify with Stripe before retrying: schedule={}, subscription={}",
                    schedule == null ? null : schedule.getId(),
                    subscriptionId,
                    readbackFailure);
            BillingDomainException pending = new BillingDomainException(
                    "PAYMENT_PROCESSING",
                    "Subscription downgrade result is unknown; verify with Stripe before retrying");
            pending.addSuppressed(originalFailure);
            pending.addSuppressed(readbackFailure);
            throw pending;
        }
        if (readback != null) {
            log.warn(
                    "Downgrade schedule update timed out but remote readback confirmed the target state: schedule={}, subscription={}",
                    schedule == null ? null : schedule.getId(),
                    subscriptionId);
            return readback;
        }
        try {
            releaseUnconfiguredDowngrade(schedule.getId(), subscriptionId,
                    new DowngradeSource(currentPhaseStart, currentPhaseEnd, preservedTrialEnd, currency,
                            currentPriceId, quantity, schedule), preserveCancellation);
        } catch (StripeException cleanupFailure) {
            throw new BillingDomainException("PAYMENT_PROCESSING", "Downgrade cleanup requires verification", cleanupFailure);
        }
        throw new BillingDomainException(
                "PAYMENT_PROCESSING",
                "Subscription downgrade failed and requires verification",
                originalFailure);
    }

    private void releaseUnconfiguredDowngrade(String scheduleId, String subscriptionId,
            DowngradeSource source, boolean preserveCancellation) throws StripeException {
        var schedule = retrieveStripeSubscriptionSchedule(scheduleId);
        if (schedule == null || !scheduleId.equals(schedule.getId()) || !subscriptionId.equals(schedule.getSubscription())
                || !"active".equals(schedule.getStatus()) || schedule.getPhases() == null || schedule.getPhases().size() != 1
                || (schedule.getMetadata() != null && !schedule.getMetadata().isEmpty())) return;
        var phase = findSchedulePhase(schedule.getPhases(), source.phaseStart(), source.phaseEnd());
        if (phase == null || !Objects.equals(phase.getTrialEnd(), source.trialEnd())) return;
        validateCurrentPhaseShape(phase, source.priceId(), source.quantity(), source.currency());
        var remote = retrieveStripeSubscription(subscriptionId);
        if (!scheduleId.equals(remote.getSchedule()) || !subscriptionId.equals(remote.getId())
                || !Objects.equals(remote.getCurrentPeriodEnd(), source.phaseEnd())
                || !source.priceId().equals(requireSingleSubscriptionItem(remote).getPrice().getId())) return;
        releaseStripeSubscriptionSchedule(schedule, SubscriptionScheduleReleaseParams.builder()
                .setPreserveCancelDate(true).build());
        if (preserveCancellation) {
            Subscription restored = retrieveStripeSubscription(subscriptionId);
            if (!subscriptionId.equals(restored.getId()) || hasText(restored.getSchedule())
                    || !Objects.equals(restored.getCurrentPeriodEnd(), source.phaseEnd())
                    || !source.priceId().equals(requireSingleSubscriptionItem(restored).getPrice().getId())) {
                throw downgradeConflict("cancellation_restore_unverified");
            }
            if (!Boolean.TRUE.equals(restored.getCancelAtPeriodEnd()) && restored.getCancelAt() == null) {
                var result = updateStripeSubscription(restored, SubscriptionUpdateParams.builder()
                        .setCancelAtPeriodEnd(true).build());
                if (result == null || !Boolean.TRUE.equals(result.getCancelAtPeriodEnd())) {
                    throw downgradeConflict("cancellation_restore_unverified");
                }
            }
        }
    }

    private SubscriptionSchedule verifyDowngradeApplied(
            String scheduleId,
            String subscriptionId,
            Long currentPhaseStart,
            Long currentPhaseEnd,
            String currentPriceId,
            long quantity,
            String currency,
            Long preservedTrialEnd,
            SubscriptionPlanEntity targetPlan) throws StripeException {
        if (!hasText(scheduleId)) {
            return null;
        }
        SubscriptionSchedule schedule = retrieveStripeSubscriptionSchedule(scheduleId);
        if (schedule == null || !scheduleId.equals(schedule.getId()) || !subscriptionId.equals(schedule.getSubscription())
                || !scheduleMatchesPlanChange(new DowngradeSource(currentPhaseStart, currentPhaseEnd,
                        preservedTrialEnd, currency, currentPriceId, quantity, schedule), targetPlan)
                || !"downgrade".equals(schedule.getMetadata().get("change_type"))) return null;
        Subscription subscription = retrieveStripeSubscription(subscriptionId);
        if (subscription == null || !subscriptionId.equals(subscription.getId())
                || !scheduleId.equals(subscription.getSchedule())
                || !Boolean.FALSE.equals(subscription.getCancelAtPeriodEnd()) || subscription.getCancelAt() != null
                || !Objects.equals(subscription.getCurrentPeriodStart(), currentPhaseStart)
                || !Objects.equals(subscription.getCurrentPeriodEnd(), currentPhaseEnd)
                || !currentPriceId.equals(requireSingleSubscriptionItem(subscription).getPrice().getId())
                || (preservedTrialEnd != null && !Objects.equals(subscription.getTrialEnd(), preservedTrialEnd))) {
            return null;
        }
        return schedule;
    }

    static SubscriptionScheduleCreateParams buildDowngradeScheduleCreateParams(String stripeSubscriptionId) {
        return SubscriptionScheduleCreateParams.builder()
                .setFromSubscription(stripeSubscriptionId)
                .build();
    }

    static SubscriptionScheduleUpdateParams buildDowngradeScheduleUpdateParams(
            String clerkUserId,
            SubscriptionPlanEntity targetPlan,
            Long currentPhaseStart,
            Long currentPhaseEnd,
            String currentPriceId,
            Long quantity) {
        return buildDowngradeScheduleUpdateParams(
                clerkUserId, targetPlan, currentPhaseStart, currentPhaseEnd,
                currentPriceId, quantity, null, targetPlan == null ? null : targetPlan.getCurrency());
    }

    static SubscriptionScheduleUpdateParams buildDowngradeScheduleUpdateParams(
            String clerkUserId,
            SubscriptionPlanEntity targetPlan,
            Long currentPhaseStart,
            Long currentPhaseEnd,
            String currentPriceId,
            Long quantity,
            Long currentTrialEnd,
            String currentCurrency) {
        SubscriptionScheduleUpdateParams.Phase.Builder currentPhaseBuilder =
                SubscriptionScheduleUpdateParams.Phase.builder()
                        .setCurrency(hasText(currentCurrency) ? currentCurrency : targetPlan.getCurrency())
                        .setStartDate(currentPhaseStart)
                        .setEndDate(currentPhaseEnd)
                        .setProrationBehavior(SubscriptionScheduleUpdateParams.Phase.ProrationBehavior.NONE)
                        .addItem(SubscriptionScheduleUpdateParams.Phase.Item.builder()
                                .setPrice(currentPriceId)
                                .setQuantity(quantity)
                                .build());
        if (currentTrialEnd != null) {
            currentPhaseBuilder.setTrialEnd(currentTrialEnd);
        }
        return SubscriptionScheduleUpdateParams.builder()
                .setEndBehavior(SubscriptionScheduleUpdateParams.EndBehavior.RELEASE)
                .setProrationBehavior(SubscriptionScheduleUpdateParams.ProrationBehavior.NONE)
                .addPhase(currentPhaseBuilder.build())
                .addPhase(SubscriptionScheduleUpdateParams.Phase.builder()
                        .setCurrency(targetPlan.getCurrency())
                        .setStartDate(currentPhaseEnd)
                        .setIterations(1L)
                        .setProrationBehavior(SubscriptionScheduleUpdateParams.Phase.ProrationBehavior.NONE)
                        .addItem(SubscriptionScheduleUpdateParams.Phase.Item.builder()
                                .setPrice(targetPlan.getStripePriceId())
                                .setQuantity(1L)
                                .build())
                        .build())
                .putMetadata("clerk_user_id", clerkUserId)
                .putMetadata("pending_plan_code", targetPlan.getPlanCode())
                .putMetadata("change_type", "downgrade")
                .build();
    }

    private Long currentPhaseStart(SubscriptionSchedule schedule, Subscription stripeSubscription) {
        Long periodStart = stripeSubscription.getCurrentPeriodStart();
        Long periodEnd = stripeSubscription.getCurrentPeriodEnd();
        if (schedule != null && schedule.getPhases() != null) {
            for (SubscriptionSchedule.Phase phase : schedule.getPhases()) {
                if (periodStart != null && periodEnd != null
                        && Objects.equals(phase.getStartDate(), periodStart)
                        && Objects.equals(phase.getEndDate(), periodEnd)) {
                    return phase.getStartDate();
                }
            }
        }
        if (schedule != null && schedule.getCurrentPhase() != null && schedule.getCurrentPhase().getStartDate() != null) {
            return schedule.getCurrentPhase().getStartDate();
        }
        if (periodStart != null) {
            return periodStart;
        }
        return Instant.now().getEpochSecond();
    }

    private SubscriptionSchedule retrieveReusableSchedule(String scheduleId) throws StripeException {
        if (scheduleId == null || scheduleId.isBlank()) {
            return null;
        }
        SubscriptionSchedule schedule = retrieveStripeSubscriptionSchedule(scheduleId);
        return switch (schedule.getStatus()) {
            case "active", "not_started" -> schedule;
            default -> null;
        };
    }

    private void releaseScheduleIfReusable(String scheduleId) throws StripeException {
        SubscriptionSchedule schedule = retrieveReusableSchedule(scheduleId);
        if (schedule == null) {
            return;
        }
        releaseStripeSubscriptionSchedule(schedule, SubscriptionScheduleReleaseParams.builder()
                .setPreserveCancelDate(false)
                .build());
    }

    private static SubscriptionItem requireSingleSubscriptionItem(Subscription stripeSubscription) {
        if (stripeSubscription.getItems() == null
                || stripeSubscription.getItems().getData() == null
                || stripeSubscription.getItems().getData().size() != 1) {
            throw new BillingDomainException("INVALID_SUBSCRIPTION_ITEMS", "Subscription must contain one item");
        }
        SubscriptionItem item = stripeSubscription.getItems().getData().get(0);
        if (item.getPrice() == null || item.getPrice().getId() == null) {
            throw new BillingDomainException("INVALID_SUBSCRIPTION_ITEMS", "Subscription item price is missing");
        }
        return item;
    }

    // A released schedule no longer controls renewal. Once its target phase
    // has begun, the outstanding invoice still needs the original reservation.
    static boolean awaitingPlanSettlement(UserSubscriptionEntity current, Subscription remote) {
        return current.getPendingEffectiveAt() != null && hasText(current.getPendingPlanCode())
                && !current.getPendingPlanCode().equals(current.getPlanCode())
                && !IntroTrialPlans.isIntroTrialPlanCode(current.getPlanCode())
                && hasText(current.getStripeSubscriptionId())
                && current.getStripeSubscriptionId().equals(remote.getId())
                && hasText(remote.getLatestInvoice())
                && Objects.equals(current.getPendingEffectiveAt().toEpochSecond(ZoneOffset.UTC),
                        remote.getCurrentPeriodStart());
    }

    private void clearPendingScheduleState(UserSubscriptionEntity current, boolean keepReservation) {
        LocalDateTime now = LocalDateTime.now();
        userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, current.getId())
                .set(UserSubscriptionEntity::getStripeScheduleId, null)
                .set(!keepReservation, UserSubscriptionEntity::getPendingPlanCode, null)
                .set(!keepReservation, UserSubscriptionEntity::getPendingEffectiveAt, null)
                .set(UserSubscriptionEntity::getUpdatedAt, now));
        current.setStripeScheduleId(null);
        if (!keepReservation) {
            current.setPendingPlanCode(null);
            current.setPendingEffectiveAt(null);
        }
        current.setUpdatedAt(now);
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second != null && !second.isBlank() ? second : null;
    }

    // A preference response confirms renewal intent. Only an unambiguous paid
    // renewal of the same plan may extend access before the invoice webhook.
    private boolean confirmedPaidRenewal(UserSubscriptionEntity current, Subscription updated, Invoice invoice) {
        if (invoice == null || !"paid".equals(invoice.getStatus()) || Boolean.TRUE.equals(invoice.getPaidOutOfBand())
                || !"subscription_cycle".equals(invoice.getBillingReason()) || !hasText(invoice.getPaymentIntent())
                || !hasText(current.getPlanCode()) || current.getPendingEffectiveAt() != null) return false;
        try {
            UnattemptedRenewal.verifyPaidSuccessor(current, updated, invoice, resolveBusinessNowEpoch(updated));
            var plan = requireRuntimePlan(current.getPlanCode());
            var price = updated.getItems().getData().get(0).getPrice();
            if (!Objects.equals(plan.getBillingInterval(), price.getRecurring().getInterval())
                    || !price.getId().equals(plan.getStripePriceId())
                        && zonePricing.skuCodeForPriceId(price.getId()).filter(current.getPlanCode()::equals).isEmpty())
                return false;
            var order = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getStripeInvoiceId, invoice.getId()).last("LIMIT 1"));
            if (order != null && (!"completed".equals(order.getStatus())
                    || !current.getClerkUserId().equals(order.getClerkUserId())
                    || !updated.getId().equals(order.getStripeSubscriptionId())
                    || !invoice.getPaymentIntent().equals(order.getStripePaymentIntentId()))) return false;
            if (studyPaymentEvents.hasInvoiceRefund(invoice.getId(), invoice.getPaymentIntent())
                    || studyPaymentEvents.hasPaymentDispute(invoice.getPaymentIntent())) return false;
            var payment = retrieveStripePaymentIntent(invoice.getPaymentIntent());
            return payment != null && invoice.getPaymentIntent().equals(payment.getId())
                    && "succeeded".equals(payment.getStatus())
                    && invoice.getAmountPaid().equals(payment.getAmountReceived())
                    && invoice.getCurrency().equals(payment.getCurrency())
                    && invoice.getCustomer().equals(payment.getCustomer());
        } catch (BillingDomainException | StripeException unverified) {
            // Missing or conflicting evidence defers the period to normal settlement.
            return false;
        }
    }

    private void syncCancellationFields(UserSubscriptionEntity current, Subscription updated, Invoice invoice) {
        LocalDateTime now = LocalDateTime.now();
        // A past_due webhook may already have mirrored an unpaid period. Matching
        // dates alone cannot make that restricted row active again.
        boolean grantsAccess = BillingEntitlementPolicy.allowsPlanRefresh(updated.getStatus());
        boolean samePaidPeriod = BillingEntitlementPolicy.allowsPlanRefresh(current.getStatus())
                && BillingPeriodTimes.verifiedZone(current, updated.getCurrentPeriodStart(), updated.getCurrentPeriodEnd()) != null;
        boolean updatePeriod = grantsAccess && !awaitingPlanSettlement(current, updated)
                && (samePaidPeriod || confirmedPaidRenewal(current, updated, invoice));
        boolean updateStatus = !grantsAccess || updatePeriod;
        userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, current.getId())
                .set(UserSubscriptionEntity::getCancelAtPeriodEnd, updated.getCancelAtPeriodEnd())
                .set(updateStatus, UserSubscriptionEntity::getStatus, updated.getStatus())
                .set(updatePeriod, UserSubscriptionEntity::getCurrentPeriodStart, fromEpoch(updated.getCurrentPeriodStart()))
                .set(updatePeriod, UserSubscriptionEntity::getCurrentPeriodEnd, fromEpoch(updated.getCurrentPeriodEnd()))
                .set(updatePeriod, UserSubscriptionEntity::getCurrentPeriodTimeZone, "UTC")
                .set(UserSubscriptionEntity::getLastSyncedAt, now)
                .set(UserSubscriptionEntity::getUpdatedAt, now));
        current.setCancelAtPeriodEnd(Boolean.TRUE.equals(updated.getCancelAtPeriodEnd()));
        if (updateStatus) current.setStatus(updated.getStatus());
        if (updatePeriod) {
            current.setCurrentPeriodStart(fromEpoch(updated.getCurrentPeriodStart()));
            current.setCurrentPeriodEnd(fromEpoch(updated.getCurrentPeriodEnd()));
            current.setCurrentPeriodTimeZone("UTC");
        }
        current.setLastSyncedAt(now);
    }

    private UserSubscriptionEntity getOrCreateUserSubscription(String clerkUserId) {
        UserSubscriptionEntity entity = findByUser(clerkUserId);
        if (entity != null) {
            return entity;
        }
        LocalDateTime now = LocalDateTime.now();
        userSubscriptionMapper.insertFreeIfAbsent(clerkUserId, now);
        UserSubscriptionEntity persisted =
                userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        if (persisted == null) {
            throw new IllegalStateException(
                    "Failed to create or load user subscription: " + clerkUserId);
        }
        return persisted;
    }

    private String ensureStripeCustomer(
            UserSubscriptionEntity userSubscription,
            String clerkUserId,
            String customerEmail) {
        if (!hasText(customerEmail)) customerEmail = clerkClient.getUserEmail(clerkUserId);
        if (!hasText(customerEmail)) throw new BillingDomainException("CUSTOMER_EMAIL_UNAVAILABLE", "Verified account email is unavailable");
        if (userSubscription.getStripeCustomerId() != null
                && !userSubscription.getStripeCustomerId().isBlank()) {
            try {
                Customer customer = retrieveStripeCustomer(userSubscription.getStripeCustomerId());
                if (customer == null || Boolean.TRUE.equals(customer.getDeleted())) {
                    // 本地映射指向已删除/不存在的 Customer（测试账号清理、账号迁移）：
                    // 仅 free-like 合同可自愈（清引用后重建）；有效订阅继续报错，避免丢了合同。
                    if (isFreeLikeContract(userSubscription) && clearStoredStripeCustomer(userSubscription)) {
                        return ensureStripeCustomer(userSubscription, clerkUserId, customerEmail);
                    }
                    throw new BillingDomainException("STRIPE_CUSTOMER_NOT_FOUND", "Customer is unavailable");
                }
                String owner = customer.getMetadata() == null ? null : customer.getMetadata().get("clerk_user_id");
                if (hasText(owner) && !clerkUserId.equals(owner))
                    throw new BillingDomainException("STRIPE_CUSTOMER_NOT_FOUND", "Customer ownership cannot be verified");
                // 本地用户映射是归属事实；若旧 Customer 尚无 metadata，补齐已验证归属。
                if (!customerEmail.equalsIgnoreCase(java.util.Objects.toString(customer.getEmail(), "")) || !hasText(owner))
                    updateStripeCustomer(customer, CustomerUpdateParams.builder().setEmail(customerEmail)
                .putMetadata("clerk_user_id", clerkUserId).build());
                return customer.getId();
            } catch (StripeException e) {
                if (shouldRetrySubscriptionCheckoutWithFreshCustomer(userSubscription, e) && clearStoredStripeCustomer(userSubscription))
                    return ensureStripeCustomer(userSubscription, clerkUserId, customerEmail);
                throw stripeFailure("Verify Stripe customer email failed", e);
            }
        }
        CustomerCreateParams.Builder builder = CustomerCreateParams.builder()
                .putMetadata("clerk_user_id", clerkUserId);
        if (customerEmail != null && !customerEmail.isBlank()) {
            builder.setEmail(customerEmail);
        }
        try {
            Customer customer = createStripeCustomer(builder.build());
            userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                    .eq(UserSubscriptionEntity::getId, userSubscription.getId())
                    .isNull(UserSubscriptionEntity::getStripeCustomerId)
                    .set(UserSubscriptionEntity::getStripeCustomerId, customer.getId())
                    .set(UserSubscriptionEntity::getUpdatedAt, LocalDateTime.now()));
            userSubscription.setStripeCustomerId(customer.getId());
            return customer.getId();
        } catch (StripeException e) {
            throw stripeFailure("Create Stripe customer failed", e);
        }
    }

    Session createStripeCheckoutSession(SessionCreateParams params) throws StripeException {
        RequestOptions options = RequestOptions.builder()
                .setIdempotencyKey("checkout:" + params.getMetadata().get("checkout_attempt_id")).build();
        return guardedCheckout(params, options, () -> Session.create(params, options));
    }

    Session createStripeCheckoutSession(SessionCreateParams params, RequestOptions options) throws StripeException {
        return guardedCheckout(params, options, () -> Session.create(params, options));
    }

    Session guardedCheckout(SessionCreateParams params, RequestOptions options,
                                    CheckoutCreationGuard.Create create) throws StripeException {
        var metadata = params.getMetadata();
        String scope = switch (metadata.get("purchase_type")) {
            case "study_pass" -> "study_pass";
            case "addon" -> "addon:" + metadata.get("addon_code");
            default -> "membership";
        };
        return checkoutGuard.create(params.getClientReferenceId(), scope, params.getCustomer(),
                metadata.get("checkout_attempt_id"), options.getIdempotencyKey(), create,
                BillingDomainServiceImpl::findUnconfirmedCheckout);
    }

    static Session findUnconfirmedCheckout(String customer, String attempt, String sessionId) throws StripeException {
        if (sessionId != null) return Session.retrieve(sessionId);
        Session match = null;
        for (var page : Session.list(Map.of("customer", customer, "limit", 100L)).autoPagingIterable()) {
            if (page.getMetadata() == null || !attempt.equals(page.getMetadata().get("checkout_attempt_id"))) continue;
            if (match != null) return null;
            match = page;
        }
        return match;
    }

    Customer createStripeCustomer(CustomerCreateParams params) throws StripeException {
        return Customer.create(params);
    }

    com.stripe.model.billingportal.Configuration retrieveStripePortalConfiguration(String id) throws StripeException { return com.stripe.model.billingportal.Configuration.retrieve(id); }

    Customer retrieveStripeCustomer(String id) throws StripeException { return Customer.retrieve(id); }
    Customer updateStripeCustomer(Customer customer, CustomerUpdateParams params) throws StripeException { return customer.update(params); }

    Product retrieveStripeProduct(String productId) throws StripeException {
        return Product.retrieve(productId);
    }

    com.stripe.model.billingportal.Session createStripeBillingPortalSession(
            com.stripe.param.billingportal.SessionCreateParams params) throws StripeException {
        return com.stripe.model.billingportal.Session.create(params);
    }

    Invoice retrieveStripeInvoice(String invoiceId) throws StripeException {
        return Invoice.retrieve(invoiceId);
    }

    Charge retrieveStripeCharge(String chargeId) throws StripeException {
        return Charge.retrieve(chargeId);
    }

    PaymentIntent retrieveStripePaymentIntent(String paymentIntentId) throws StripeException {
        return PaymentIntent.retrieve(paymentIntentId);
    }

    List<Invoice> listStripeCustomerInvoices(String customerId) throws StripeException {
        InvoiceCollection invoices = Invoice.list(InvoiceListParams.builder()
                .setCustomer(customerId)
                .setLimit(100L)
                .build());
        return invoices == null || invoices.getData() == null ? List.of() : invoices.getData();
    }

    Session retrieveStripeCheckoutSession(String sessionId) throws StripeException {
        return Session.retrieve(sessionId, com.stripe.param.checkout.SessionRetrieveParams.builder().addExpand("line_items").build(), null);
    }

    Session expireStripeCheckoutSession(Session session) throws StripeException {
        return session.expire();
    }

    Subscription retrieveStripeSubscription(String subscriptionId) throws StripeException {
        return Subscription.retrieve(subscriptionId);
    }

    Subscription updateStripeSubscription(
            Subscription subscription,
            SubscriptionUpdateParams params) throws StripeException {
        return subscription.update(params);
    }

    SubscriptionSchedule retrieveStripeSubscriptionSchedule(String scheduleId) throws StripeException {
        return SubscriptionSchedule.retrieve(scheduleId);
    }

    SubscriptionSchedule createStripeSubscriptionSchedule(
            SubscriptionScheduleCreateParams params,
            RequestOptions options) throws StripeException {
        return SubscriptionSchedule.create(params, options);
    }

    SubscriptionSchedule updateStripeSubscriptionSchedule(
            SubscriptionSchedule schedule,
            SubscriptionScheduleUpdateParams params,
            RequestOptions options) throws StripeException {
        return schedule.update(params, options);
    }

    SubscriptionSchedule releaseStripeSubscriptionSchedule(
            SubscriptionSchedule schedule,
            SubscriptionScheduleReleaseParams params) throws StripeException {
        return schedule.release(params);
    }

    Subscription updateStripeSubscription(
            Subscription subscription,
            SubscriptionUpdateParams params,
            RequestOptions options) throws StripeException {
        return subscription.update(params, options);
    }

    List<Invoice> listOpenSubscriptionInvoices(String subscriptionId) throws StripeException {
        InvoiceCollection invoices = Invoice.list(InvoiceListParams.builder()
                .setSubscription(subscriptionId)
                .setStatus(InvoiceListParams.Status.OPEN)
                .setLimit(10L)
                .build());
        return invoices == null || invoices.getData() == null ? List.of() : invoices.getData();
    }

    void reconcileRenewalCancellation(RenewalCancellationTasks.Task task) {
        requireStripeConfigured();
        var before = userSubscriptionMapper.selectByUser(task.user());
        if (before == null || !task.subscription().equals(before.getStripeSubscriptionId())) return;
        Long recoveryId = before.getPaymentRecoveryId();
        var next = recoveryId == null ? null : paymentRecoveryService.followingRenewal(task.user(), recoveryId);
        new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            var current = userSubscriptionMapper.selectByUserForUpdate(task.user());
            if (current == null || !task.subscription().equals(current.getStripeSubscriptionId())) return;
            if (!renewalTasks.lockClaim(task)) return;
            if (!Objects.equals(recoveryId, current.getPaymentRecoveryId()))
                throw new BillingDomainException("PAYMENT_PROCESSING", "Recovery changed during cancellation");
            assertRecoveryMutationAllowed(current, true);
            try {
                var live = retrieveStripeSubscription(task.subscription());
                if (recoveryId != null) {
                    if (next == null || !task.invoice().equals(next.invoice().getId()))
                        throw new BillingDomainException("PAYMENT_PROCESSING", "Cannot verify the next recovery invoice");
                    paymentRecoveryService.releasePaidCycle(current, next);
                }
                if (!UnattemptedRenewal.cancelIfDue(this, current, live, true, task)) {
                    // A paid successor must finish the normal Recovery handoff before we act.
                    if (recoveryId != null)
                        throw new BillingDomainException("PAYMENT_PROCESSING", "Renewal payment requires verification");
                    stopPaidRenewalAtPeriodEnd(task, current, live);
                }
            } catch (StripeException e) {
                throw stripeFailure("Verify interrupted subscription cancellation", e);
            }
        });
    }

    private void stopPaidRenewalAtPeriodEnd(RenewalCancellationTasks.Task task, UserSubscriptionEntity current,
            Subscription live) throws StripeException {
        Invoice paid = retrieveStripeInvoice(task.invoice());
        UnattemptedRenewal.verifyPaidSuccessor(current, live, paid, resolveBusinessNowEpoch(live));
        if (!Boolean.TRUE.equals(live.getCancelAtPeriodEnd())) {
            try {
                updateStripeSubscription(live, SubscriptionUpdateParams.builder().setCancelAtPeriodEnd(true).build());
            } catch (com.stripe.exception.ApiConnectionException lostResponse) {
                // Only the readback below can confirm this write.
            }
            live = retrieveStripeSubscription(task.subscription());
            UnattemptedRenewal.verifyPaidSuccessor(current, live, paid, resolveBusinessNowEpoch(live));
        }
        if (!Boolean.TRUE.equals(live.getCancelAtPeriodEnd()))
            throw new BillingDomainException("PAYMENT_PROCESSING", "Paid renewal cancellation not confirmed");

        // invoice.paid owns fulfillment. Do not move its period, grant quota or detach its contract here.
        if (!Boolean.TRUE.equals(current.getCancelAtPeriodEnd())) {
            int changed = userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                    .eq(UserSubscriptionEntity::getId, current.getId())
                    .eq(UserSubscriptionEntity::getStripeSubscriptionId, task.subscription())
                    .set(UserSubscriptionEntity::getCancelAtPeriodEnd, true)
                    .set(UserSubscriptionEntity::getUpdatedAt, LocalDateTime.now()));
            if (changed != 1) throw new BillingDomainException("PAYMENT_PROCESSING", "Subscription changed");
            current.setCancelAtPeriodEnd(true);
        }
        renewalTasks.finished(task.user(), task.subscription(), task.invoice());
    }

    void pauseUnattemptedRenewal(Invoice invoice) throws StripeException {
        invoice.update(Map.of("auto_advance", false,
                        "metadata", Map.of(UnattemptedRenewal.MARKER, invoice.getSubscription())),
                RequestOptions.builder().setIdempotencyKey("cancel-before-collection:" + invoice.getId()).build());
    }

    void endUnpaidSubscription(Subscription subscription, SubscriptionSchedule schedule) throws StripeException {
        var params = SubscriptionRecoveryStripeGateway.cancelParams();
        if (schedule == null) subscription.cancel(params);
        else schedule.cancel(params);
    }

    void syncEndedRenewal(UserSubscriptionEntity current, Subscription canceled) {
        subscriptionSync.applyConfirmedCancellation(current, canceled);
    }

    Invoice voidStripeInvoice(String invoiceId) throws StripeException {
        return Invoice.retrieve(invoiceId).voidInvoice();
    }

    InvoiceItem createStripeInvoiceItem(
            String customerId,
            String subscriptionId,
            Integer amountCents,
            String currency,
            String description,
            String idempotencyKey) throws StripeException {
        return InvoiceItem.create(
                InvoiceItemCreateParams.builder()
                        .setCustomer(customerId)
                        .setSubscription(subscriptionId)
                        .setAmount(amountCents == null ? 0L : amountCents.longValue())
                        .setCurrency(currency == null ? "usd" : currency)
                        .setDescription(description)
                        .build(),
                RequestOptions.builder().setIdempotencyKey(idempotencyKey).build());
    }

    Invoice createStripeSubscriptionInvoice(
            String customerId,
            String subscriptionId,
            String idempotencyKey) throws StripeException {
        return Invoice.create(
                InvoiceCreateParams.builder()
                        .setCustomer(customerId)
                        .setSubscription(subscriptionId)
                        .setAutoAdvance(true)
                        .build(),
                RequestOptions.builder().setIdempotencyKey(idempotencyKey).build());
    }

    boolean clearStoredStripeCustomer(UserSubscriptionEntity userSubscription) {
        if (userSubscription == null || !hasText(userSubscription.getStripeCustomerId())) {
            return false;
        }
        String oldCustomerId = userSubscription.getStripeCustomerId();
        int updated = userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, userSubscription.getId())
                .eq(UserSubscriptionEntity::getStripeCustomerId, oldCustomerId)
                .set(UserSubscriptionEntity::getStripeCustomerId, null)
                .set(UserSubscriptionEntity::getUpdatedAt, LocalDateTime.now()));
        if (updated == 1) {
            userSubscription.setStripeCustomerId(null);
            return true;
        }
        return false;
    }

    static boolean shouldRetrySubscriptionCheckoutWithFreshCustomer(
            UserSubscriptionEntity userSubscription,
            StripeException exception) {
        if (userSubscription == null || !hasText(userSubscription.getStripeCustomerId())) {
            return false;
        }
        return isFreeLikeContract(userSubscription) && isMissingStripeCustomer(exception);
    }

    /** free/已取消，或仅有本地 mock 订阅引用：Customer 失效时允许重建，不影响真实合同。 */
    static boolean isFreeLikeContract(UserSubscriptionEntity userSubscription) {
        if (userSubscription == null) {
            return false;
        }
        String status = normalizeNullableText(userSubscription.getStatus());
        String tier = normalizeNullableText(userSubscription.getTier());
        boolean freeLikeState = userSubscription.getPlanCode() == null
                && ("free".equals(tier) || "free".equals(status) || "canceled".equals(status));
        boolean localMockSubscriptionState = hasText(userSubscription.getStripeSubscriptionId())
                && !isRealStripeReference(userSubscription.getStripeSubscriptionId());
        return freeLikeState || localMockSubscriptionState;
    }

    static boolean isMissingStripeCustomer(StripeException exception) {
        if (!(exception instanceof InvalidRequestException)) {
            return false;
        }
        String message = normalizeNullableText(exception.getMessage());
        String code = normalizeNullableText(exception.getCode());
        return message.contains("no such customer")
                || ("resource_missing".equals(code) && message.contains("customer"))
                || message.contains("permanently deleted");
    }

    static boolean isMissingStripeSubscription(StripeException exception) {
        if (!(exception instanceof InvalidRequestException)) {
            return false;
        }
        String message = normalizeNullableText(exception.getMessage());
        String code = normalizeNullableText(exception.getCode());
        return message.contains("no such subscription")
                || ("resource_missing".equals(code) && message.contains("subscription"));
    }

    private SubscriptionPlanEntity requirePlan(String planCode) {
        return requirePlan(planCode, true);
    }

    private SubscriptionPlanEntity requirePlan(String planCode, boolean requireStripePrice) {
        String normalizedPlanCode = normalizePlanCode(planCode);
        SubscriptionPlanEntity plan = subscriptionPlanMapper.selectOne(
                new LambdaQueryWrapper<SubscriptionPlanEntity>()
                        .eq(SubscriptionPlanEntity::getPlanCode, normalizedPlanCode)
                        .eq(SubscriptionPlanEntity::getIsActive, true)
                        .last("LIMIT 1"));
        if (plan == null) {
            throw new BillingDomainException("INVALID_PLAN", "Unknown or inactive plan: " + normalizedPlanCode);
        }
        if (requireStripePrice
                && (plan.getStripePriceId() == null || !plan.getStripePriceId().startsWith("price_"))) {
            throw new BillingDomainException("PLAN_PRICE_NOT_CONFIGURED", "Stripe Price is not configured: " + normalizedPlanCode);
        }
        return plan;
    }

    private SubscriptionPlanEntity requireCurrentPlan(UserSubscriptionEntity current) {
        if (current == null) {
            throw new BillingDomainException("SUBSCRIPTION_NOT_FOUND", "Active subscription not found");
        }
        if (hasText(current.getPlanCode())) {
            // A retired plan can remain active on Stripe after new sales stop.
            return requireRuntimePlan(current.getPlanCode());
        }
        if (hasText(current.getPendingPlanCode())
                && ("active".equals(current.getStatus()) || "trialing".equals(current.getStatus()))) {
            SubscriptionPlanEntity repairedPlan = requirePlan(current.getPendingPlanCode());
            repairActivatedInitialSubscription(current, repairedPlan);
            return repairedPlan;
        }
        throw new BillingDomainException("SUBSCRIPTION_STATE_INVALID", "Current subscription plan is missing");
    }

    private void repairActivatedInitialSubscription(UserSubscriptionEntity current, SubscriptionPlanEntity plan) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime currentPeriodStart = current.getCurrentPeriodStart();
        LocalDateTime currentPeriodEnd = current.getCurrentPeriodEnd();
        String startTimeZone = current.getCurrentPeriodTimeZone();
        String endTimeZone = current.getCurrentPeriodTimeZone();
        Boolean cancelAtPeriodEnd = current.getCancelAtPeriodEnd();
        String status = current.getStatus();
        try {
            if (hasText(current.getStripeSubscriptionId())) {
                Subscription subscription = Subscription.retrieve(current.getStripeSubscriptionId());
                status = subscription.getStatus();
                cancelAtPeriodEnd = Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd());
                if (subscription.getCurrentPeriodStart() != null) {
                    currentPeriodStart = fromEpoch(subscription.getCurrentPeriodStart());
                    startTimeZone = "UTC";
                }
                if (subscription.getCurrentPeriodEnd() != null) {
                    currentPeriodEnd = fromEpoch(subscription.getCurrentPeriodEnd());
                    endTimeZone = "UTC";
                }
            }
        } catch (StripeException e) {
            throw stripeFailure("Repair subscription state failed", e);
        }

        LocalDateTime quotaPeriodEnd = currentPeriodEnd;
        String currentPeriodTimeZone = java.util.Objects.equals(startTimeZone, endTimeZone) ? startTimeZone : null;
        String quotaPeriodTimeZone = currentPeriodTimeZone;
        if ("year".equals(plan.getBillingInterval()) && currentPeriodStart != null) {
            quotaPeriodEnd = currentPeriodStart.plusMonths(1);
            quotaPeriodTimeZone = startTimeZone;
        }

        userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, current.getId())
                .set(UserSubscriptionEntity::getTier, plan.getTier())
                .set(UserSubscriptionEntity::getPlanCode, plan.getPlanCode())
                .set(UserSubscriptionEntity::getStatus, status)
                .set(UserSubscriptionEntity::getCurrentPeriodStart, currentPeriodStart)
                .set(UserSubscriptionEntity::getCurrentPeriodEnd, currentPeriodEnd)
                .set(UserSubscriptionEntity::getQuotaPeriodStart, currentPeriodStart)
                .set(UserSubscriptionEntity::getQuotaPeriodEnd, quotaPeriodEnd)
                .set(UserSubscriptionEntity::getCurrentPeriodTimeZone, currentPeriodTimeZone)
                .set(UserSubscriptionEntity::getQuotaPeriodTimeZone, quotaPeriodTimeZone)
                .set(UserSubscriptionEntity::getCancelAtPeriodEnd, Boolean.TRUE.equals(cancelAtPeriodEnd))
                .set(UserSubscriptionEntity::getPendingPlanCode, null)
                .set(UserSubscriptionEntity::getPendingEffectiveAt, null)
                .set(UserSubscriptionEntity::getLastSyncedAt, now)
                .set(UserSubscriptionEntity::getUpdatedAt, now));
        current.setTier(plan.getTier());
        current.setPlanCode(plan.getPlanCode());
        current.setStatus(status);
        current.setCurrentPeriodStart(currentPeriodStart);
        current.setCurrentPeriodEnd(currentPeriodEnd);
        current.setQuotaPeriodStart(currentPeriodStart);
        current.setQuotaPeriodEnd(quotaPeriodEnd);
        current.setCurrentPeriodTimeZone(currentPeriodTimeZone);
        current.setQuotaPeriodTimeZone(quotaPeriodTimeZone);
        current.setCancelAtPeriodEnd(Boolean.TRUE.equals(cancelAtPeriodEnd));
        current.setPendingPlanCode(null);
        current.setPendingEffectiveAt(null);
        current.setLastSyncedAt(now);
        current.setUpdatedAt(now);
    }

    private String normalizePlanCode(String planCode) {
        if (planCode == null || planCode.isBlank()) {
            throw new BillingDomainException("INVALID_PLAN", "planCode is required");
        }
        return planCode.trim();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String normalizeNullableText(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private String normalizeCurrency(String currency) {
        return hasText(currency) ? currency.toLowerCase(Locale.ROOT) : "usd";
    }

    private SubscriptionPlanEntity requireRuntimePlan(String planCode) {
        SubscriptionPlanEntity plan = subscriptionPlanMapper.selectOne(
                new LambdaQueryWrapper<SubscriptionPlanEntity>()
                        .eq(SubscriptionPlanEntity::getPlanCode, planCode)
                        .last("LIMIT 1"));
        if (plan == null) {
            throw new BillingDomainException("INVALID_PLAN", "Unknown plan: " + planCode);
        }
        return plan;
    }

    private AddonPackageDefEntity requireAddon(String addonCode) {
        AddonPackageDefEntity addon = addonPackageDefMapper.selectOne(
                new LambdaQueryWrapper<AddonPackageDefEntity>()
                        .eq(AddonPackageDefEntity::getAddonCode, addonCode)
                        .eq(AddonPackageDefEntity::getIsActive, true)
                        .last("LIMIT 1"));
        if (addon == null) {
            throw new BillingDomainException("INVALID_ADDON", "Unknown or inactive add-on: " + addonCode);
        }
        if (addon.getStripePriceId() == null || !addon.getStripePriceId().startsWith("price_")) {
            throw new BillingDomainException("ADDON_PRICE_NOT_CONFIGURED", "Stripe Price is not configured: " + addonCode);
        }
        if (addon.getValidityMonths() == null || addon.getValidityMonths() <= 0) {
            throw new BillingDomainException(
                    "INVALID_ADDON_SNAPSHOT",
                    "Add-on validity must be positive: " + addonCode);
        }
        return addon;
    }

    private UserSubscriptionEntity requireCurrentSubscription(String clerkUserId) {
        UserSubscriptionEntity entity = paymentRecoveryAccessService == null ? findByUser(clerkUserId)
                : userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        if (entity == null || entity.getStripeSubscriptionId() == null) {
            throw new BillingDomainException("SUBSCRIPTION_NOT_FOUND", "Active subscription not found");
        }
        return entity;
    }

    private UserSubscriptionEntity findByUser(String clerkUserId) {
        return userSubscriptionMapper.selectOne(
                new LambdaQueryWrapper<UserSubscriptionEntity>()
                        .eq(UserSubscriptionEntity::getClerkUserId, clerkUserId)
                        .last("LIMIT 1"));
    }

    private RechargeOrderEntity insertPendingOrder(
            String clerkUserId,
            String orderType,
            String featureCode,
            String packageCode,
            String planCode,
            String addonCode,
            long quotaAmount,
            Integer validityMonthsSnapshot,
            int priceCents,
            String currency,
            String stripeSessionId,
            String paymentIntentId,
            String subscriptionId) {
        LocalDateTime now = LocalDateTime.now();
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setOrderNo(generateOrderNo());
        order.setOrderType(orderType);
        order.setClerkUserId(clerkUserId);
        order.setFeatureCode(featureCode);
        order.setPackageCode(packageCode);
        order.setPlanCode(planCode);
        order.setAddonCode(addonCode);
        order.setQuotaAmount(quotaAmount);
        order.setValidityMonthsSnapshot(validityMonthsSnapshot);
        order.setPriceCents(priceCents);
        order.setCurrency(currency == null ? "usd" : currency);
        order.setStripeSessionId(stripeSessionId);
        order.setStripePaymentIntentId(paymentIntentId);
        order.setStripeSubscriptionId(subscriptionId);
        order.setStatus("pending");
        order.setCreatedAt(now);
        order.setUpdatedAt(now);
        if (rechargeOrderMapper.insert(order) != 1) throw new IllegalStateException("Checkout order not persisted");
        return order;
    }

    private void insertCompletedMockSubscriptionOrder(
            String clerkUserId,
            SubscriptionPlanEntity plan,
            String stripeSessionId,
            String subscriptionId,
            LocalDateTime paidAt) {
        insertCompletedMockSubscriptionOrder(
                clerkUserId, plan, stripeSessionId, subscriptionId, paidAt, "subscription_initial");
    }

    private void insertCompletedMockSubscriptionOrder(
            String clerkUserId,
            SubscriptionPlanEntity plan,
            String stripeSessionId,
            String subscriptionId,
            LocalDateTime paidAt,
            String orderType) {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setOrderNo(generateOrderNo());
        order.setOrderType(orderType == null || orderType.isBlank() ? "subscription_initial" : orderType);
        order.setClerkUserId(clerkUserId);
        order.setFeatureCode("subscription");
        order.setPackageCode(plan.getPlanCode());
        order.setPlanCode(plan.getPlanCode());
        order.setQuotaAmount(0L);
        order.setPriceCents(plan.getPriceCents());
        order.setCurrency(normalizeCurrency(plan.getCurrency()));
        order.setStripeSessionId(stripeSessionId);
        order.setStripeSubscriptionId(subscriptionId);
        order.setStatus("completed");
        order.setPaidAt(paidAt);
        order.setCreatedAt(paidAt);
        order.setUpdatedAt(paidAt);
        rechargeOrderMapper.insert(order);
    }

    private void insertPendingUpgradeOrder(
            String orderNo,
            String clerkUserId,
            SubscriptionPlanEntity currentPlan,
            SubscriptionPlanEntity targetPlan,
            UserSubscriptionEntity current,
            UpgradeChargeQuote quote,
            Session session,
            Long canceledAt) {
        LocalDateTime now = LocalDateTime.now();
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setOrderNo(orderNo);
        order.setOrderType("subscription_upgrade_manual");
        order.setClerkUserId(clerkUserId);
        order.setFeatureCode("subscription");
        order.setPackageCode(targetPlan.getPlanCode());
        order.setPlanCode(currentPlan.getPlanCode());
        order.setTargetPlanCode(targetPlan.getPlanCode());
        order.setQuotaAmount(0L);
        order.setPriceCents(quote.getAmountCents());
        order.setQuotedAmountCents(quote.getAmountCents());
        order.setUpgradeChargeType(quote.getChargeType());
        order.setCurrency(normalizeCurrency(targetPlan.getCurrency()));
        order.setStripeSessionId(session.getId());
        order.setStripePaymentIntentId(session.getPaymentIntent());
        order.setStripeSubscriptionId(current.getStripeSubscriptionId());
        order.setStatus("checkout_created");
        order.setSwitchAttempts(0);
        // biz_context 兼容旧解析：snapshot 读取器只取已知键，新增 zone 字段对旧订单无影响。
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("snapshot_version", quote.getSnapshotVersion() > 0 ? quote.getSnapshotVersion() : 2);
        if (canceledAt != null) snapshot.put("checkout_canceled_at", canceledAt);
        snapshot.put("current_tier", currentPlan.getTier());
        snapshot.put("target_tier", targetPlan.getTier());
        snapshot.put("current_interval", currentPlan.getBillingInterval());
        snapshot.put("target_interval", targetPlan.getBillingInterval());
        snapshot.put("source_type", quote.getSourceType());
        snapshot.put("source_order_no", quote.getSourceOrderNo());
        snapshot.put("source_payment_intent_id", quote.getSourcePaymentIntentId());
        snapshot.put("remaining_annual_months_excluding_current", quote.getRemainingAnnualMonthsExcludingCurrent());
        snapshot.put("pricing_formula", quote.getPricingFormula());
        snapshot.put("source_invoice_id", String.valueOf(quote.getSourceInvoiceId()));
        snapshot.put("subscription_latest_invoice_id", quote.getSubscriptionLatestInvoiceId());
        snapshot.put("current_net_paid_cents", quote.getCurrentNetPaidCents());
        if (quote.getSnapshotVersion() >= UpgradeChargeCalculator.TRANSFER_VERSION) {
            snapshot.put("carried_credit_cents", quote.getCarriedCreditCents());
            snapshot.put("target_price_cents", targetPlan.getPriceCents());
        }
        snapshot.put("credit_cents", quote.getCreditCents());
        snapshot.put("switch_strategy", quote.getSwitchStrategy());
        snapshot.put("old_period_start", quote.getOldPeriodStart().toString());
        snapshot.put("old_period_end", quote.getOldPeriodEnd().toString());
        snapshot.put("old_period_time_zone", quote.getOldPeriodTimeZone());
        var targetZone = zonePricing.registryBinding(targetPlan.getStripePriceId()).orElse(null);
        if (targetZone != null) {
            snapshot.put("pricing_zone", targetZone.zoneCode());
            snapshot.put("price_version", targetZone.priceVersion());
        }
        String upgradeCountry = purchaseCountry();
        if (upgradeCountry != null) {
            snapshot.put("pricing_country", upgradeCountry);
        }
        order.setBizContext(GSON.toJson(snapshot));
        order.setCreatedAt(now);
        order.setUpdatedAt(now);
        if (rechargeOrderMapper.insert(order) != 1) throw new IllegalStateException("Upgrade order not persisted");
    }

    private void markPendingUpgradeCheckout(UserSubscriptionEntity current, String orderNo, Session session) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime expiresAt = fromEpoch(session.getExpiresAt());
        userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, current.getId())
                .set(UserSubscriptionEntity::getPendingUpgradeOrderNo, orderNo)
                .set(UserSubscriptionEntity::getPendingUpgradeExpiresAt, expiresAt)
                .set(UserSubscriptionEntity::getUpdatedAt, now));
        current.setPendingUpgradeOrderNo(orderNo);
        current.setPendingUpgradeExpiresAt(expiresAt);
        current.setUpdatedAt(now);
    }

    static String buildManualUpgradeCheckoutIdempotencyKey(String orderNo) {
        return "manual-upgrade-checkout:" + orderNo;
    }

    static Long upgradeExpiry(LocalDateTime end, ZoneId zone, Instant now) {
        if (end == null || zone == null || !end.atZone(zone).toInstant().isAfter(now.plusSeconds(3600))) {
            throw new BillingDomainException("SUBSCRIPTION_CHANGE_PENDING",
                    "Upgrades are paused during the final hour of the subscription period");
        }
        long cutoff = BillingPeriodTimes.epoch(end, zone) - 900;
        return cutoff > now.getEpochSecond() + 86400 ? null : cutoff;
    }

    SessionCreateParams buildManualUpgradeCheckoutParams(
            String customerId,
            String clerkUserId,
            SubscriptionPlanEntity currentPlan,
            SubscriptionPlanEntity targetPlan,
            UserSubscriptionEntity current,
            UpgradeChargeQuote quote,
            String orderNo,
            String requestedSuccessUrl,
            String requestedCancelUrl,
            String resumeToken,
            SessionCreateParams.PaymentIntentData paymentIntentData) {
        SessionCreateParams.Builder builder = SessionCreateParams.builder()
                .putMetadata("checkout_attempt_id", UUID.randomUUID().toString())
                .setMode(SessionCreateParams.Mode.PAYMENT)
                .setCurrency(targetPlan.getCurrency())
                .setAllowPromotionCodes(true)
                .setCustomer(customerId)
                .setClientReferenceId(clerkUserId)
                .setSuccessUrl(resolveCheckoutSuccessUrl(requestedSuccessUrl, resumeToken))
                .setCancelUrl(resolveCheckoutCancelUrl(requestedCancelUrl))
                .addLineItem(SessionCreateParams.LineItem.builder()
                        .setQuantity(1L)
                        .setPriceData(SessionCreateParams.LineItem.PriceData.builder()
                                .setCurrency(normalizeCurrency(targetPlan.getCurrency()))
                                .setUnitAmount((long) quote.getAmountCents())
                                .setProductData(SessionCreateParams.LineItem.PriceData.ProductData.builder()
                                        .setName("Subscription upgrade to " + targetPlan.getPlanCode())
                                        .build())
                                .build())
                        .build())
                .setInvoiceCreation(SessionCreateParams.InvoiceCreation.builder()
                        .setEnabled(true)
                        .setInvoiceData(SessionCreateParams.InvoiceCreation.InvoiceData.builder()
                                .setDescription("Subscription upgrade charge from "
                                        + currentPlan.getPlanCode() + " to " + targetPlan.getPlanCode())
                                .putMetadata("purchase_type", "subscription_upgrade_manual")
                                .putMetadata("upgrade_order_no", orderNo)
                                .putMetadata("pricing_region", pricingService.pricingRegion())
                                .putMetadata("clerk_user_id", clerkUserId)
                                .putMetadata("current_plan_code", currentPlan.getPlanCode())
                                .putMetadata("target_plan_code", targetPlan.getPlanCode())
                                .putMetadata("current_subscription_id", current.getStripeSubscriptionId())
                                .build())
                        .build())
                .putMetadata("purchase_type", "subscription_upgrade_manual")
                .putMetadata("upgrade_order_no", orderNo)
                .putMetadata("pricing_region", pricingService.pricingRegion())
                .putMetadata("clerk_user_id", clerkUserId)
                .putMetadata("current_plan_code", currentPlan.getPlanCode())
                .putMetadata("target_plan_code", targetPlan.getPlanCode())
                .putMetadata("current_subscription_id", current.getStripeSubscriptionId())
                .setPaymentIntentData(paymentIntentData);
        Long expiry = upgradeExpiry(quote.getOldPeriodEnd(),
                BillingPeriodTimes.zoneOrNull(quote.getOldPeriodTimeZone()), Instant.now());
        if (expiry != null) builder.setExpiresAt(expiry);
        putAllMetadata(builder, zoneMetadata(targetPlan.getStripePriceId()));
        applyCheckoutProductDescription(builder, targetPlan.getStripeProductId(), targetPlan.getPlanCode(), targetPlan.getCurrency());
        return builder.build();
    }

    /**
     * Mirrors the Stripe Product description into the Hosted Checkout confirmation area.
     * Product descriptions remain managed in Stripe so every subscription checkout, including
     * manual upgrades that use an ad-hoc PriceData line item, shows the same plan explanation.
     * A description lookup must not prevent a customer from paying when Stripe's product API is
     * temporarily unavailable.
     */
    private void applyCheckoutProductDescription(
            SessionCreateParams.Builder builder,
            String stripeProductId,
            String planCode, String currency) {
        if (IntroTrialPlans.isIntroTrialPlanCode(planCode)) {
            // 区选价（请求作用域路由）优先：文案金额必须与 Checkout line item 同源；
            // 转正价取同区同版本 renewal 绑定，与 initialPurchaseQuote 同链路。
            // legacy 路径用目录 Price 按币种实读重定价，对区币种没有 currency_option，不可走。
            var zoneTrial = zonePricing.newPurchaseSelection(
                    planCode, ZonePricingSelectionService.KIND_SUBSCRIPTION_PLAN).orElse(null);
            if (zoneTrial != null && zoneTrial.renewalPriceId() != null) {
                SubscriptionPlanEntity catalogTrial = requirePlan(planCode);
                SubscriptionPlanEntity renewalPlan = requirePlan(zoneTrial.renewalSkuCode());
                String zoneMessage = "Get Verla Pro for " + catalogTrial.getTrialDays() + " days for "
                        + formatBillingMoney(zoneTrial.amountMinor(), zoneTrial.currency())
                        + ". After " + catalogTrial.getTrialDays() + " days, renews at "
                        + formatBillingMoney(zoneTrial.renewalAmountMinor(), zoneTrial.currency())
                        + " per " + renewalPlan.getBillingInterval()
                        + " unless you cancel. Cancel anytime.";
                builder.setCustomText(SessionCreateParams.CustomText.builder()
                        .setSubmit(SessionCreateParams.CustomText.Submit.builder().setMessage(zoneMessage).build()).build());
                return;
            }
            SubscriptionPlanEntity trial = pricedPlan(requirePlan(planCode), currency, true);
            SubscriptionPlanEntity renewal = pricedPlan(requirePlan(resolveConversionPlanCode(trial)), currency, true);
            String message = "Get Verla Pro for " + trial.getTrialDays() + " days for " + formatBillingMoney(trial.getPriceCents(), currency)
                    + ". After " + trial.getTrialDays() + " days, renews at " + formatBillingMoney(renewal.getPriceCents(), currency)
                    + " per " + renewal.getBillingInterval() + " unless you cancel. Cancel anytime.";
            builder.setCustomText(SessionCreateParams.CustomText.builder()
                    .setSubmit(SessionCreateParams.CustomText.Submit.builder().setMessage(message).build()).build());
            return;
        }
        if (!hasText(stripeProductId)) {
            return;
        }
        try {
            Product product = retrieveStripeProduct(stripeProductId);
            if (!hasText(product.getDescription())) {
                return;
            }
            builder.setCustomText(SessionCreateParams.CustomText.builder()
                    .setSubmit(SessionCreateParams.CustomText.Submit.builder()
                            .setMessage(product.getDescription().trim())
                            .build())
                    .build());
        } catch (StripeException e) {
            log.warn("Unable to load Stripe Product description for Checkout: planCode={}, productId={}",
                    planCode, stripeProductId, e);
        }
    }

    private String formatBillingMoney(int amount, String currency) {
        java.util.Currency currencyUnit = java.util.Currency.getInstance(currency.toUpperCase(Locale.ROOT));
        // 零小数币种（krw 等）最小单位即主单位：2490 分不得先除以 100 显示成 ₩25。
        int fractionDigits = Math.max(0, currencyUnit.getDefaultFractionDigits());
        java.text.NumberFormat format = java.text.NumberFormat.getCurrencyInstance(
                "brl".equals(currency) ? Locale.forLanguageTag("pt-BR") : Locale.US);
        format.setCurrency(currencyUnit);
        // currency 实例默认两位小数模式，setCurrency 不会同步位数：零小数币种必须显式收零，否则 ₩2,490 会带出 .00。
        format.setMinimumFractionDigits(fractionDigits);
        format.setMaximumFractionDigits(fractionDigits);
        return format.format(java.math.BigDecimal.valueOf(amount, fractionDigits));
    }

    private BillingPlan toPlan(SubscriptionPlanEntity entity) {
        String offerKind = hasText(entity.getOfferKind())
                ? entity.getOfferKind()
                : (IntroTrialPlans.isIntroTrialPlanCode(entity.getPlanCode())
                ? IntroTrialPlans.OFFER_KIND_BASIC_PAID_TRIAL
                : IntroTrialPlans.OFFER_KIND_STANDARD);
        return BillingPlan.builder()
                .planCode(entity.getPlanCode())
                .tier(entity.getTier())
                .offerKind(offerKind)
                .billingInterval(entity.getBillingInterval())
                .trialDays(entity.getTrialDays())
                .convertsToPlanCode(entity.getConvertsToPlanCode())
                .stripeProductId(entity.getStripeProductId())
                .stripePriceId(entity.getStripePriceId())
                .priceCents(entity.getPriceCents())
                .currency(entity.getCurrency())
                .assignmentQuota(entity.getAssignmentQuota())
                .assignmentQuotaUnit("time")
                .detectionQuota(entity.getDetectionQuota())
                .detectionQuotaUnit("words")
                .humanizerQuota(entity.getHumanizerQuota())
                .humanizerQuotaUnit("words")
                .noteInfographicQuota(entity.getNoteInfographicQuota() == null ? 0L : entity.getNoteInfographicQuota())
                .noteInfographicQuotaUnit("time")
                .examPrepInfographicQuota(entity.getExamPrepInfographicQuota() == null ? 0L : entity.getExamPrepInfographicQuota())
                .examPrepInfographicQuotaUnit("time")
                .maxFiles(entity.getMaxFiles())
                .maxFollowupEdits(entity.getMaxFollowupEdits())
                .allowedOutputTypes(entity.getAllowedOutputTypes())
                .build();
    }

    private BillingAddon toAddon(AddonPackageDefEntity entity) {
        return BillingAddon.builder()
                .addonCode(entity.getAddonCode())
                .featureCode(entity.getFeatureCode())
                .stripeProductId(entity.getStripeProductId())
                .stripePriceId(entity.getStripePriceId())
                .quotaAmount(entity.getQuotaAmount())
                .quotaUnit(resolveQuotaUnit(entity.getFeatureCode()))
                .validityMonths(entity.getValidityMonths())
                .priceCents(entity.getPriceCents())
                .currency(entity.getCurrency())
                .build();
    }

    private String resolveQuotaUnit(String featureCode) {
        if ("ai_detection".equals(featureCode) || "humanizer".equals(featureCode)) {
            return "words";
        }
        return "time";
    }

    private PaymentRecoveryAccess recoveryAccess(UserSubscriptionEntity entity) {
        if (entity == null || paymentRecoveryAccessService == null) return PaymentRecoveryAccess.none();
        PaymentRecoveryAccess result = paymentRecoveryAccessService.resolve(entity.getClerkUserId(), entity.getStripeSubscriptionId());
        return result == null ? PaymentRecoveryAccess.none() : result;
    }

    private boolean hasExpiredRecoveryPaidCycle(PaymentRecoveryAccess access) {
        return access.summary() != null && "PAID".equals(access.summary().state()) && !access.paidCycleValid();
    }

    private void assertRecoveryFeatureAllowed(UserSubscriptionEntity current, String action) {
        PaymentRecoveryAccess access = recoveryAccess(current);
        if (access.locked()) throw com.studyagent.common.exception.BusinessException.withData(
                com.studyagent.common.api.ApiCode.PAYMENT_RECOVERY_REQUIRED,
                com.studyagent.common.exception.CommercialBlockData.builder().reasonCode("payment_recovery_required")
                        .paymentRecoveryId(access.summary() == null ? null : access.summary().recoveryId())
                        .blockedAction(action).purchaseProductId("membership").build());
    }

    private void assertRecoveryMutationAllowed(UserSubscriptionEntity current) {
        assertRecoveryMutationAllowed(current, false);
    }

    private void assertRecoveryMutationAllowed(UserSubscriptionEntity current, boolean userLocked) {
        PaymentRecoveryAccess access = userLocked && current != null && paymentRecoveryAccessService != null
                ? paymentRecoveryAccessService.resolveForUpdate(current.getClerkUserId(), current.getStripeSubscriptionId())
                : recoveryAccess(current);
        if (access == null) access = PaymentRecoveryAccess.none();
        PaymentRecoverySummary summary = access.summary();
        if(current!=null && contractMutations!=null && contractMutations.inFlight(current.getStripeSubscriptionId(),userLocked))
            throw new BillingDomainException("PAYMENT_PROCESSING","A subscription contract update is being reconciled");
        boolean closedHistory = summary != null && Set.of("EXPIRED", "CANCELED", "SWITCHED").contains(java.util.Objects.toString(summary.state(), ""));
        if (access.locked() || (summary != null && (summary.replacement() != null
                || !closedHistory && ("PENDING".equals(summary.renewalSyncState()) || "REVIEW".equals(summary.renewalSyncState()))
                || !Set.of("PAID", "EXPIRED", "CANCELED", "SWITCHED").contains(summary.state())))) {
            throw new BillingDomainException("PAYMENT_PROCESSING", "Payment recovery must be reconciled before changing this subscription");
        }
    }

    private SubscriptionResult toResult(UserSubscriptionEntity entity) {
        String status = entity.getStatus();
        String tier = entity.getTier();
        PaymentRecoveryAccess recovery = recoveryAccess(entity);
        PaymentRecoverySummary summary = recovery.summary();
        boolean recoveryControlsAccess = recovery.locked() || recovery.paidCycleValid() || hasExpiredRecoveryPaidCycle(recovery);
        // Frontend unpaid contract uses free (not lapsed), even after Free hard-cut.
        if (summary == null && ("canceled".equalsIgnoreCase(status)
                || "free".equalsIgnoreCase(status)
                || "lapsed".equalsIgnoreCase(status))) {
            status = "free";
            tier = "free";
        }
        BillingAccessState accessState = BillingEntitlementPolicy.resolveAccessState(
                status,
                Boolean.TRUE.equals(entity.getCancelAtPeriodEnd()),
                entity.getGraceEndAt(),
                LocalDateTime.now());
        boolean expiredOneTimeTrial = isExpiredOneTimeProTrial(entity);
        if (expiredOneTimeTrial) {
            status = "free";
            tier = "free";
        }
        boolean canConsume = !expiredOneTimeTrial
                && BillingEntitlementPolicy.allowsPaidEntitlementConsumption(
                        status, entity.getGraceEndAt(), LocalDateTime.now());
        boolean canRefresh = !expiredOneTimeTrial
                && BillingEntitlementPolicy.allowsPlanRefresh(status);
        boolean canPurchaseAddon = !expiredOneTimeTrial
                && BillingEntitlementPolicy.allowsAddonPurchase(status);
        boolean introTrialUsed = entity.getIntroTrialUsedAt() != null;
        boolean onIntroTrial = !expiredOneTimeTrial
                && (IntroTrialPlans.isIntroTrialPlanCode(entity.getPlanCode())
                || IntroTrialPlans.PHASE_INTRO.equalsIgnoreCase(entity.getSubscriptionPhase()));
        if (recoveryControlsAccess) {
            tier = summary.displayTier();
            status = entity.getStatus();
            canConsume = !recovery.locked() && recovery.paidCycleValid();
            canRefresh = canConsume;
            canPurchaseAddon = canConsume;
            accessState = recovery.locked() ? BillingAccessState.SUSPENDED
                    : !recovery.paidCycleValid() ? BillingAccessState.TERMINATED : (Boolean.TRUE.equals(entity.getCancelAtPeriodEnd()) || "canceled".equals(status)
                    ? BillingAccessState.ACTIVE_ENDING : BillingAccessState.ACTIVE);
            onIntroTrial = false;
        }
        BasicTrialAccount basicTrial = recoveryControlsAccess ? null
                : resolveBasicTrialAccount(entity, canConsume, onIntroTrial, introTrialUsed);
        var available = resolveAvailableActions(accessState, canPurchaseAddon, introTrialUsed);
        if (recovery.locked() && summary != null && hasText(entity.getStripeSubscriptionId())
                && !Boolean.TRUE.equals(entity.getCancelAtPeriodEnd()) && !"canceled".equalsIgnoreCase(status)
                && Set.of("OPEN_AUTO", "OPEN_MANUAL", "REVIEW").contains(summary.state())) {
            available = List.of("resolve_payment", "cancel_subscription");
        }
        return SubscriptionResult.builder()
                .paymentRecovery(summary)
                .tier(tier)
                .planCode(recoveryControlsAccess ? summary.displayPlanCode() : entity.getPlanCode())
                .legacyPro(isLegacyPro(entity, canConsume, onIntroTrial, LocalDateTime.now()))
                .status(status)
                .accessState(accessState)
                .canConsumePaidEntitlements(canConsume)
                .canRefreshPlan(canRefresh)
                .canPurchaseAddon(canPurchaseAddon)
                .availableActions(available)
                .stripeCustomerId(entity.getStripeCustomerId())
                .stripeSubscriptionId(entity.getStripeSubscriptionId())
                .stripeScheduleId(entity.getStripeScheduleId())
                .currentPeriodStart(recovery.paidCycleValid() ? com.studyagent.common.datetime.DateTimeFormats.fromInstant(recovery.paidPeriodStart()) : subscriptionApiTime(entity.getCurrentPeriodStart(), entity.getCurrentPeriodTimeZone()))
                .currentPeriodEnd(recovery.paidCycleValid() ? com.studyagent.common.datetime.DateTimeFormats.fromInstant(recovery.paidPeriodEnd()) : subscriptionApiTime(entity.getCurrentPeriodEnd(), entity.getCurrentPeriodTimeZone()))
                .quotaCalendarZone(AnnualQuotaWindow.calendar(entity, BillingPeriodTimes.quotaZone(entity,
                        BillingPeriodTimes.zoneOrNull(entity.getCurrentPeriodTimeZone()))))
                .quotaPeriodStart(subscriptionApiTime(entity.getQuotaPeriodStart(),
                        firstNonBlank(entity.getQuotaPeriodTimeZone(), entity.getCurrentPeriodTimeZone())))
                .quotaPeriodEnd(subscriptionApiTime(entity.getQuotaPeriodEnd(),
                        firstNonBlank(entity.getQuotaPeriodTimeZone(), entity.getCurrentPeriodTimeZone())))
                .cancelAtPeriodEnd(Boolean.TRUE.equals(entity.getCancelAtPeriodEnd()))
                .pendingPlanCode(entity.getPendingPlanCode())
                .pendingEffectiveAt(entity.getPendingEffectiveAt())
                .basicTrial(basicTrial)
                .build();
    }

    /**
     * 徽章只认当前已生效合同，不读取销售目录或未来 Schedule。
     * NULL 区/版本是既有 legacy 镜像；迁移回填的 legacy 版本同样保留，
     * 其他缺失组合不猜测。webhook 实际换价后本判断自然失效。
     */
    private boolean isLegacyPro(
            UserSubscriptionEntity entity, boolean canConsume, boolean onIntroTrial, LocalDateTime now) {
        boolean formalPro = "pro".equalsIgnoreCase(entity.getTier())
                && ("pro_monthly".equals(entity.getPlanCode()) || "pro_yearly".equals(entity.getPlanCode()));
        boolean legacyPricing = (!hasText(entity.getPricingZone()) && !hasText(entity.getPriceVersion()))
                || (hasText(entity.getPricingZone()) && "legacy".equals(entity.getPriceVersion()));
        return formalPro && legacyPricing && canConsume && !onIntroTrial
                && !"trialing".equalsIgnoreCase(entity.getStatus())
                && hasText(entity.getStripeSubscriptionId())
                && entity.getCurrentPeriodStart() != null && !entity.getCurrentPeriodStart().isAfter(now)
                && entity.getCurrentPeriodEnd() != null && entity.getCurrentPeriodEnd().isAfter(now);
    }

    private BasicTrialAccount resolveBasicTrialAccount(
            UserSubscriptionEntity entity,
            boolean canConsume,
            boolean onIntroTrial,
            boolean introTrialUsed) {
        String convertsToPlanCode = null;
        String convertsToBillingInterval = null;
        boolean oneTimeProTrial = IntroTrialPlans.isOneTimeProTrialPlanCode(
                entity == null ? null : entity.getPlanCode());
        // Subscription trials (Basic historical + Pro) expose Schedule conversion target.
        if (onIntroTrial && !oneTimeProTrial) {
            convertsToPlanCode = firstNonBlank(
                    entity.getPendingPlanCode(),
                    resolveConversionPlanCodeForUser(entity));
            convertsToBillingInterval = IntroTrialPlans.conversionBillingInterval(convertsToPlanCode);
            if (convertsToBillingInterval == null && hasText(convertsToPlanCode)) {
                SubscriptionPlanEntity conversion = subscriptionPlanMapper.selectOne(
                        new LambdaQueryWrapper<SubscriptionPlanEntity>()
                                .eq(SubscriptionPlanEntity::getPlanCode, convertsToPlanCode)
                                .last("LIMIT 1"));
                if (conversion != null) {
                    convertsToBillingInterval = conversion.getBillingInterval();
                }
            }
        }

        String eligibility;
        if (onIntroTrial && canConsume) {
            eligibility = IntroTrialPlans.ELIGIBILITY_ACTIVE_TRIAL;
        } else if (canConsume) {
            eligibility = IntroTrialPlans.ELIGIBILITY_ACTIVE_SUBSCRIPTION;
        } else if (introTrialUsed) {
            eligibility = IntroTrialPlans.ELIGIBILITY_USED;
        } else if (!introTrialEnabled) {
            eligibility = IntroTrialPlans.ELIGIBILITY_UNKNOWN;
        } else {
            eligibility = IntroTrialPlans.ELIGIBILITY_ELIGIBLE;
        }

        return BasicTrialAccount.builder()
                .eligibility(eligibility)
                .active(onIntroTrial && canConsume)
                .used(introTrialUsed)
                .eligible(IntroTrialPlans.ELIGIBILITY_ELIGIBLE.equals(eligibility))
                .endsAt(onIntroTrial && canConsume ? subscriptionApiTime(entity.getCurrentPeriodEnd(), entity.getCurrentPeriodTimeZone()) : null)
                .convertsToPlanCode(convertsToPlanCode)
                .convertsToBillingInterval(convertsToBillingInterval)
                .build();
    }

    private LocalDateTime subscriptionApiTime(LocalDateTime value, String sourceZone) {
        if (value == null || sourceZone == null || sourceZone.isBlank()) return value;
        try {
            return com.studyagent.common.datetime.DateTimeFormats.fromInstant(
                    value.atZone(java.time.ZoneId.of(sourceZone)).toInstant());
        } catch (java.time.DateTimeException invalidSource) {
            log.warn("Subscription period has an invalid source zone: {}", sourceZone);
            return null;
        }
    }

    private SubscriptionResult freeSubscription() {
        boolean hardCut = introTrialEnabled;
        return SubscriptionResult.builder()
                .tier("free")
                .legacyPro(false)
                .status("free")
                .accessState(BillingAccessState.TERMINATED)
                .canConsumePaidEntitlements(false)
                .canRefreshPlan(false)
                .canPurchaseAddon(false)
                .availableActions(hardCut
                        ? List.of("subscribe", "start_intro_trial")
                        : List.of("subscribe"))
                .isAdmin(false)
                .isQuotaVip(false)
                .effectiveMaxFiles(3)
                .effectiveMaxFollowupEdits(hardCut ? 0 : 3)
                .effectiveAllowedOutputTypes(List.of("writing"))
                .cancelAtPeriodEnd(false)
                .basicTrial(BasicTrialAccount.builder()
                        .eligibility(hardCut
                                ? IntroTrialPlans.ELIGIBILITY_ELIGIBLE
                                : IntroTrialPlans.ELIGIBILITY_UNKNOWN)
                        .active(false)
                        .used(false)
                        .eligible(hardCut)
                        .build())
                .build();
    }

    private List<String> resolveAvailableActions(
            BillingAccessState accessState,
            boolean canPurchaseAddon) {
        return resolveAvailableActions(accessState, canPurchaseAddon, false);
    }

    private List<String> resolveAvailableActions(
            BillingAccessState accessState,
            boolean canPurchaseAddon,
            boolean introTrialUsed) {
        java.util.ArrayList<String> actions = new java.util.ArrayList<>();
        if (canPurchaseAddon) {
            actions.add("purchase_addon");
        }
        switch (accessState) {
            case ACTIVE -> actions.addAll(List.of("change_plan", "cancel_subscription"));
            case ACTIVE_ENDING -> actions.add("resume_subscription");
            case GRACE, PAYMENT_PENDING, SUSPENDED -> actions.add("resolve_payment");
            case TERMINATED -> {
                actions.add("subscribe");
                if (!introTrialUsed && introTrialEnabled) {
                    actions.add("start_intro_trial");
                }
            }
        }
        return List.copyOf(actions);
    }

    private List<String> parseAllowedOutputTypes(String rawAllowedOutputTypes) {
        if (rawAllowedOutputTypes == null || rawAllowedOutputTypes.isBlank()) {
            return List.of("writing");
        }
        String[] parsed = GSON.fromJson(rawAllowedOutputTypes, String[].class);
        if (parsed == null || parsed.length == 0) {
            return List.of("writing");
        }
        return List.of(parsed);
    }

    private String withSessionId(String url) {
        if (url.contains("{CHECKOUT_SESSION_ID}")) {
            return url;
        }
        return url + (url.contains("?") ? "&" : "?") + "session_id={CHECKOUT_SESSION_ID}";
    }

    String resolveCheckoutSuccessUrl(String requestedUrl, String resumeToken) {
        String resolved = resolveCheckoutReturnUrl(requestedUrl, successUrl);
        String withResumeToken = appendQueryParam(resolved, "resumeToken", resumeToken);
        return withSessionId(withResumeToken);
    }

    String resolveMockCheckoutSuccessUrl(String successUrl, String sessionId) {
        return successUrl.replace("{CHECKOUT_SESSION_ID}", sessionId);
    }

    String resolveUpgradeSuccessUrl(String requestedUrl, String resumeToken) {
        String resolved = resolveCheckoutReturnUrl(requestedUrl, successUrl);
        return appendQueryParam(resolved, "resumeToken", resumeToken);
    }

    String resolveCheckoutCancelUrl(String requestedUrl) {
        return resolveCheckoutReturnUrl(requestedUrl, cancelUrl);
    }

    String resolveBillingPortalReturnUrl(String requestedUrl) {
        if (!hasText(requestedUrl)) {
            throw new BillingDomainException("INVALID_RETURN_URL", "returnUrl is required");
        }
        return resolveCheckoutReturnUrl(requestedUrl, successUrl);
    }

    String resolveMockBillingPortalUrl(String returnUrl, String stripeCustomerId) {
        String configured = billingPortalMockUrl == null ? "" : billingPortalMockUrl.trim();
        if ("return-url".equalsIgnoreCase(configured)) {
            if (returnUrl.contains("mockBillingPortal=stripe")) {
                return returnUrl;
            }
            return appendQueryParam(returnUrl, "mockBillingPortal", "stripe");
        }
        String withReturn = appendEncodedQueryParam(configured, "returnUrl", returnUrl);
        return appendEncodedQueryParam(withReturn, "customer", stripeCustomerId);
    }

    private String appendQueryParam(String url, String key, String value) {
        if (!hasText(value)) {
            return url;
        }
        int fragmentIndex = url.indexOf('#');
        String fragment = fragmentIndex >= 0 ? url.substring(fragmentIndex) : "";
        String base = fragmentIndex >= 0 ? url.substring(0, fragmentIndex) : url;
        return base + (base.contains("?") ? "&" : "?") + key + "=" + value + fragment;
    }

    private String appendEncodedQueryParam(String url, String key, String value) {
        if (!hasText(value)) {
            return url;
        }
        return appendQueryParam(url, key, URLEncoder.encode(value, StandardCharsets.UTF_8));
    }

    private String resolveCheckoutReturnUrl(String requestedUrl, String fallbackUrl) {
        if (requestedUrl == null || requestedUrl.isBlank()) {
            return fallbackUrl;
        }
        String trimmed = requestedUrl.trim();
        URI uri = parseCheckoutReturnUri(trimmed);
        if (!isAllowedCheckoutReturnUri(uri)) {
            throw new BillingDomainException("INVALID_RETURN_URL", trimmed);
        }
        return trimmed;
    }

    private URI parseCheckoutReturnUri(String url) {
        try {
            return new URI(url.replace("{CHECKOUT_SESSION_ID}", "CHECKOUT_SESSION_ID"));
        } catch (URISyntaxException e) {
            throw new BillingDomainException("INVALID_RETURN_URL", url, e);
        }
    }

    private boolean isAllowedCheckoutReturnUri(URI uri) {
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null) {
            return false;
        }

        String normalizedScheme = scheme.toLowerCase(Locale.ROOT);
        String normalizedHost = host.toLowerCase(Locale.ROOT);
        if (!"https".equals(normalizedScheme) && !"http".equals(normalizedScheme)) {
            return false;
        }

        return isLocalCheckoutHost(normalizedHost)
                || isVerlaCheckoutHost(normalizedHost)
                || sameOrigin(uri, successUrl)
                || sameOrigin(uri, cancelUrl);
    }

    private boolean isLocalCheckoutHost(String host) {
        return "localhost".equals(host) || "127.0.0.1".equals(host) || "::1".equals(host);
    }

    private boolean isVerlaCheckoutHost(String host) {
        return "verla.io".equals(host) || host.endsWith(".verla.io");
    }

    private boolean sameOrigin(URI candidate, String configuredUrl) {
        if (configuredUrl == null || configuredUrl.isBlank()) {
            return false;
        }
        URI configured = parseCheckoutReturnUri(configuredUrl);
        return originOf(candidate).equals(originOf(configured));
    }

    private String originOf(URI uri) {
        int port = uri.getPort();
        return uri.getScheme().toLowerCase(Locale.ROOT)
                + "://"
                + uri.getHost().toLowerCase(Locale.ROOT)
                + (port >= 0 ? ":" + port : "");
    }

    private void requireStripeConfigured() {
        if (!isStripeConfigured()) {
            throw new BillingDomainException("STRIPE_NOT_CONFIGURED", "Stripe Secret Key is not configured");
        }
    }

    private boolean isStripeConfigured() {
        return stripeSecretKey != null && !stripeSecretKey.isBlank() && !stripeSecretKey.equals("sk_test_xxx");
    }

    private BillingDomainException stripeFailure(String message, StripeException cause) {
        return new BillingDomainException("STRIPE_ERROR", message + ": " + cause.getMessage(), cause);
    }

    private LocalDateTime fromEpoch(Long value) {
        return value == null ? null : LocalDateTime.ofInstant(Instant.ofEpochSecond(value), ZoneOffset.UTC);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ConvertedYearlyTrialMigrationOutcome migrateConvertedYearlyTrialToMonthly(String clerkUserId) {
        requireStripeConfigured();
        if (!hasText(clerkUserId)) {
            return ConvertedYearlyTrialMigrationOutcome.SKIPPED;
        }
        UserSubscriptionEntity current = findByUser(clerkUserId);
        if (current == null || !hasText(current.getStripeSubscriptionId())) {
            return ConvertedYearlyTrialMigrationOutcome.SKIPPED;
        }
        if (paymentRecoveryAccessService != null) {
            current = userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
            if (current == null || !hasText(current.getStripeSubscriptionId())) return ConvertedYearlyTrialMigrationOutcome.SKIPPED;
        }
        assertRecoveryMutationAllowed(current, true);
        // Only subscriptions that actually came out of the retired yearly Pro Trial SKU: a plain
        // annual purchase must never be touched by this remediation.
        if (!hasCompletedYearlyProTrialOrder(clerkUserId)) {
            return ConvertedYearlyTrialMigrationOutcome.SKIPPED;
        }
        SubscriptionPlanEntity currentPlan = requireCurrentPlan(current);
        if (!"year".equals(currentPlan.getBillingInterval())) {
            return ConvertedYearlyTrialMigrationOutcome.SKIPPED;
        }
        SubscriptionPlanEntity monthlyPlan = requirePlan(IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_MONTHLY);
        try {
            Subscription subscription = retrieveStripeSubscription(current.getStripeSubscriptionId());
            releaseScheduleIfReusable(firstNonBlank(current.getStripeScheduleId(), subscription.getSchedule()));
            List<Invoice> unpaidInvoices = listOpenSubscriptionInvoices(subscription.getId());
            for (Invoice unpaid : unpaidInvoices) {
                voidStripeInvoice(unpaid.getId());
            }
            if (Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd())) {
                // The user already asked to stop renewing: voiding the unpaid annual invoice is all
                // this remediation should do, otherwise we would silently re-subscribe them.
                return unpaidInvoices.isEmpty()
                        ? ConvertedYearlyTrialMigrationOutcome.SKIPPED
                        : ConvertedYearlyTrialMigrationOutcome.VOIDED_ONLY_CANCEL_AT_PERIOD_END;
            }
            if (!unpaidInvoices.isEmpty()) {
                switchConvertedAnnualTrialToMonthly(subscription, monthlyPlan, clerkUserId);
                return ConvertedYearlyTrialMigrationOutcome.VOIDED_AND_SWITCHED_TO_MONTHLY;
            }
            scheduleMonthlySwitchAtPeriodEnd(subscription, monthlyPlan, clerkUserId);
            return ConvertedYearlyTrialMigrationOutcome.SCHEDULED_MONTHLY_AT_PERIOD_END;
        } catch (StripeException e) {
            throw stripeFailure("Migrate converted yearly Pro Trial to monthly failed", e);
        }
    }

    private boolean hasCompletedYearlyProTrialOrder(String clerkUserId) {
        if (!hasText(clerkUserId)) {
            return false;
        }
        Long count = rechargeOrderMapper.selectCount(
                new LambdaQueryWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getClerkUserId, clerkUserId)
                        .eq(RechargeOrderEntity::getOrderType, IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL)
                        .eq(RechargeOrderEntity::getPlanCode, IntroTrialPlans.PRO_TRIAL_PLAN_CODE_YEARLY)
                        .in(RechargeOrderEntity::getStatus, List.of("paid", "completed", "switching")));
        return count != null && count > 0;
    }

    /**
     * Switches an unpaid annual subscription to Pro monthly: the cycle restarts today and the month
     * that starts now is charged immediately, because the annual invoice it replaced was voided.
     * Idempotency keys are derived from the subscription so a retry cannot double-charge.
     */
    private void switchConvertedAnnualTrialToMonthly(
            Subscription subscription,
            SubscriptionPlanEntity monthlyPlan,
            String clerkUserId) throws StripeException {
        monthlyPlan = pricedPlan(monthlyPlan, BillingPricingService.subscriptionCurrency(subscription), false);
        String idempotencyPrefix = "annual-trial-monthly-fix:" + subscription.getId();
        SubscriptionItem item = requireSingleSubscriptionItem(subscription);
        long trialEnd = LocalDateTime.now(ZoneOffset.UTC).plusMonths(1).toEpochSecond(ZoneOffset.UTC);
        Subscription updated = updateStripeSubscription(
                subscription,
                SubscriptionUpdateParams.builder()
                        .setProrationBehavior(SubscriptionUpdateParams.ProrationBehavior.NONE)
                        .setCancelAtPeriodEnd(false)
                        .setTrialEnd(trialEnd)
                        .addItem(SubscriptionUpdateParams.Item.builder()
                                .setId(item.getId())
                                .setPrice(monthlyPlan.getStripePriceId())
                                .setQuantity(item.getQuantity() == null ? 1L : item.getQuantity())
                                .build())
                .putMetadata("clerk_user_id", clerkUserId)
                        .putMetadata("change_type", "annual_trial_conversion_monthly_fix")
                        .build(),
                RequestOptions.builder().setIdempotencyKey(idempotencyPrefix + ":switch").build());
        String customerId = firstNonBlank(updated.getCustomer(), subscription.getCustomer());
        createStripeInvoiceItem(
                customerId,
                subscription.getId(),
                monthlyPlan.getPriceCents(),
                monthlyPlan.getCurrency(),
                "Pro monthly (converted from the annual Pro Trial plan)",
                idempotencyPrefix + ":item");
        createStripeSubscriptionInvoice(customerId, subscription.getId(), idempotencyPrefix + ":invoice");
    }

    /**
     * Leaves the paid annual term untouched and only lines up the monthly plan from the moment that
     * term ends, mirroring the shape the downgrade path already uses for scheduled plan changes.
     */
    private void scheduleMonthlySwitchAtPeriodEnd(
            Subscription subscription,
            SubscriptionPlanEntity monthlyPlan,
            String clerkUserId) throws StripeException {
        monthlyPlan = pricedPlan(monthlyPlan, BillingPricingService.subscriptionCurrency(subscription), false);
        String idempotencyPrefix = "annual-trial-monthly-fix:schedule:" + subscription.getId();
        SubscriptionSchedule schedule = createStripeSubscriptionSchedule(
                SubscriptionScheduleCreateParams.builder()
                        .setFromSubscription(subscription.getId())
                        .build(),
                RequestOptions.builder().setIdempotencyKey(idempotencyPrefix + ":create").build());
        SubscriptionItem item = requireSingleSubscriptionItem(subscription);
        Long currentPhaseStart = currentPhaseStart(schedule, subscription);
        Long currentPhaseEnd = subscription.getCurrentPeriodEnd();
        Long quantity = item.getQuantity() == null ? 1L : item.getQuantity();
        SubscriptionScheduleUpdateParams updateParams = SubscriptionScheduleUpdateParams.builder()
                .setEndBehavior(SubscriptionScheduleUpdateParams.EndBehavior.RELEASE)
                .setProrationBehavior(SubscriptionScheduleUpdateParams.ProrationBehavior.NONE)
                .addPhase(SubscriptionScheduleUpdateParams.Phase.builder()
                        .setCurrency(monthlyPlan.getCurrency())
                        .setStartDate(currentPhaseStart)
                        .setEndDate(currentPhaseEnd)
                        .setProrationBehavior(SubscriptionScheduleUpdateParams.Phase.ProrationBehavior.NONE)
                        .addItem(SubscriptionScheduleUpdateParams.Phase.Item.builder()
                                .setPrice(item.getPrice().getId())
                                .setQuantity(quantity)
                                .build())
                        .build())
                .addPhase(SubscriptionScheduleUpdateParams.Phase.builder()
                        .setCurrency(monthlyPlan.getCurrency())
                        .setStartDate(currentPhaseEnd)
                        .setProrationBehavior(SubscriptionScheduleUpdateParams.Phase.ProrationBehavior.NONE)
                        .addItem(SubscriptionScheduleUpdateParams.Phase.Item.builder()
                                .setPrice(monthlyPlan.getStripePriceId())
                                .setQuantity(1L)
                                .build())
                        .build())
                .putMetadata("clerk_user_id", clerkUserId)
                .putMetadata("pending_plan_code", monthlyPlan.getPlanCode())
                .putMetadata("change_type", "annual_trial_conversion_monthly_fix")
                .build();
        updateStripeSubscriptionSchedule(
                schedule,
                updateParams,
                RequestOptions.builder().setIdempotencyKey(idempotencyPrefix + ":phases").build());
    }

    private int tierRank(String tier) {
        return tierRankStatic(tier);
    }

    /**
     * Plan-code-aware change classifier. Trial SKUs share {@code tier=basic} with
     * standard Basic, so callers must pass plan codes to avoid false NOOP.
     */
    static PlanChangeAction classifyPlanChange(
            String currentPlanCode,
            String currentTier,
            String currentInterval,
            String targetPlanCode,
            String targetTier,
            String targetInterval) {
        if (currentTier == null || currentInterval == null || targetTier == null || targetInterval == null) {
            return PlanChangeAction.UNSUPPORTED;
        }
        if (currentPlanCode != null
                && targetPlanCode != null
                && currentPlanCode.equalsIgnoreCase(targetPlanCode)) {
            return PlanChangeAction.NOOP;
        }
        boolean currentTrial = IntroTrialPlans.isIntroTrialPlanCode(currentPlanCode);
        boolean targetTrial = IntroTrialPlans.isIntroTrialPlanCode(targetPlanCode);
        boolean currentOneTimeProTrial = IntroTrialPlans.isOneTimeProTrialPlanCode(currentPlanCode);
        boolean currentProSubscriptionTrial =
                IntroTrialPlans.isProSubscriptionTrialPlanCode(currentPlanCode);
        // Cannot change into a paid trial from any existing subscription.
        if (targetTrial) {
            return PlanChangeAction.UNSUPPORTED;
        }
        // A Pro subscription trial can buy any formal plan outright: Basic, Plus and Pro are
        // all immediate paid purchases that restart the billing cycle. One-time Pro Trial has
        // no Schedule; Basic trial converts to Basic through its Schedule.
        if (currentTrial) {
            if (currentOneTimeProTrial) {
                return "pro".equalsIgnoreCase(targetTier)
                        ? PlanChangeAction.IMMEDIATE_UPGRADE
                        : PlanChangeAction.UNSUPPORTED;
            }
            if (currentProSubscriptionTrial) {
                return PlanChangeAction.IMMEDIATE_UPGRADE;
            }
            return tierRankStatic(targetTier) > tierRankStatic("basic")
                    ? PlanChangeAction.IMMEDIATE_UPGRADE
                    : PlanChangeAction.UNSUPPORTED;
        }
        if (currentTier.equals(targetTier) && currentInterval.equals(targetInterval)) {
            return PlanChangeAction.NOOP;
        }
        if (isAnnualToMonthlySwitch(currentInterval, targetInterval)) {
            return PlanChangeAction.UNSUPPORTED;
        }
        if (isSameTierIntervalSwitch(currentTier, targetTier)) {
            return isMonthlyToAnnualSwitch(currentInterval, targetInterval)
                    ? PlanChangeAction.DEFERRED_CHANGE
                    : PlanChangeAction.UNSUPPORTED;
        }
        return tierRankStatic(targetTier) > tierRankStatic(currentTier)
                ? PlanChangeAction.IMMEDIATE_UPGRADE
                : PlanChangeAction.DEFERRED_CHANGE;
    }

    /** @deprecated prefer plan-code-aware overload */
    static PlanChangeAction classifyPlanChange(
            String currentTier,
            String currentInterval,
            String targetTier,
            String targetInterval) {
        return classifyPlanChange(null, currentTier, currentInterval, null, targetTier, targetInterval);
    }

    private static boolean isSameTierIntervalSwitch(String currentTier, String targetTier) {
        return currentTier.equals(targetTier);
    }

    private static boolean isAnnualToMonthlySwitch(String currentInterval, String targetInterval) {
        return "year".equals(currentInterval) && "month".equals(targetInterval);
    }

    private static boolean isMonthlyToAnnualSwitch(String currentInterval, String targetInterval) {
        return "month".equals(currentInterval) && "year".equals(targetInterval);
    }

    private static int tierRankStatic(String tier) {
        if (tier == null) {
            return 0;
        }
        return switch (tier.toLowerCase(Locale.ROOT)) {
            case "basic", "basic_trial" -> 1;
            case "plus" -> 2;
            case "pro" -> 3;
            default -> 0;
        };
    }

    private String generateOrderNo() {
        return "RO" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                + UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase();
    }
}
