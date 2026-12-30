package com.gachi.be.domain.newsletter.pipeline;

import com.gachi.be.domain.child.repository.ChildRepository;
import com.gachi.be.domain.newsletter.entity.Newsletter;
import com.gachi.be.domain.newsletter.entity.enums.NewsletterPausedReason;
import com.gachi.be.domain.newsletter.entity.enums.NewsletterPausedStage;
import com.gachi.be.domain.newsletter.entity.enums.NewsletterStatus;
import com.gachi.be.domain.newsletter.entity.enums.ProcessingStage;
import com.gachi.be.domain.newsletter.repository.NewsletterRepository;
import com.gachi.be.domain.notification.entity.enums.NotificationLevel;
import com.gachi.be.domain.notification.entity.enums.NotificationType;
import com.gachi.be.domain.notification.service.NotificationCreateCommand;
import com.gachi.be.domain.notification.service.NotificationService;
import com.gachi.be.domain.notification.service.NotificationTemplateKey;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
@RequiredArgsConstructor
public class NewsletterPipelineStatusService {

  private static final List<NewsletterStatus> CONTENT_DUPLICATE_TARGET_STATUSES =
      List.of(
          NewsletterStatus.PENDING,
          NewsletterStatus.PROCESSING,
          NewsletterStatus.PAUSED,
          NewsletterStatus.COMPLETED);

  private final NewsletterRepository newsletterRepository;
  private final NotificationService notificationService;
  private final ChildRepository childRepository;
  private final PlatformTransactionManager transactionManager;
  private final NewsletterContentHasher newsletterContentHasher;

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void markStage(Long newsletterId, UUID runId, ProcessingStage stage) {
    newsletterRepository
        .findByIdForUpdate(newsletterId)
        .ifPresent(newsletter -> newsletter.changeProcessingStage(runId, stage));
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public UUID markProcessing(Long newsletterId) {
    return newsletterRepository
        .findByIdForUpdate(newsletterId)
        .filter(newsletter -> newsletter.getStatus() == NewsletterStatus.PENDING)
        .map(
            newsletter -> {
              newsletter.startProcessing();
              return newsletter.getProcessingRunId();
            })
        .orElse(null);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean shouldStopAfterContentCheck(
      Long newsletterId, UUID runId, String ocrText, String originalText, String contentHash) {
    return findCurrentRunForUpdate(newsletterId, runId)
        .map(
            newsletter -> {
              if (contentHash == null || contentHash.isBlank()) {
                return false;
              }
              boolean duplicated =
                  hasDuplicateContentHash(newsletterId, newsletter, contentHash)
                      || hasLegacyDuplicateContentHash(newsletterId, newsletter, contentHash);
              newsletter.updateContentHash(contentHash);
              if (duplicated) {
                newsletter.failWithSnapshot(
                    ocrText, originalText, null, "CONTENT_DUPLICATE", "동일한 내용의 가정통신문이 이미 존재합니다.");
              }
              newsletterRepository.save(newsletter);
              return duplicated;
            })
        .orElse(true);
  }

  private boolean hasDuplicateContentHash(
      Long newsletterId, Newsletter newsletter, String contentHash) {
    return newsletterRepository.existsDuplicateContentHash(
        newsletterId,
        newsletter.getUserId(),
        newsletter.getChildName(),
        contentHash,
        CONTENT_DUPLICATE_TARGET_STATUSES);
  }

  private boolean hasLegacyDuplicateContentHash(
      Long newsletterId, Newsletter newsletter, String contentHash) {
    List<Newsletter> candidates =
        newsletterRepository.findLegacyContentHashCandidates(
            newsletterId,
            newsletter.getUserId(),
            newsletter.getChildName(),
            CONTENT_DUPLICATE_TARGET_STATUSES);
    if (candidates == null || candidates.isEmpty()) {
      return false;
    }
    return candidates.stream()
        .map(Newsletter::getOriginalText)
        .map(newsletterContentHasher::hash)
        .anyMatch(candidateHash -> candidateHash.filter(contentHash::equals).isPresent());
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean markCompleted(
      Long newsletterId,
      UUID runId,
      String ocrText,
      String originalText,
      String translatedText,
      String title,
      Map<String, String> titleI18n,
      String summary) {
    return findCurrentRunForUpdate(newsletterId, runId)
        .map(
            newsletter -> {
              newsletter.complete(ocrText, originalText, translatedText, title, titleI18n, summary);
              Newsletter saved = newsletterRepository.save(newsletter);
              scheduleAnalysisCompletedNotification(saved);
              return true;
            })
        .orElse(false);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void markFailedWithSnapshot(
      Long newsletterId,
      UUID runId,
      String ocrText,
      String originalText,
      String translatedText,
      String failureStage,
      String failureReason) {
    findCurrentRunForUpdate(newsletterId, runId)
        .ifPresent(
            newsletter -> {
              newsletter.failWithSnapshot(
                  ocrText, originalText, translatedText, failureStage, failureReason);
              newsletterRepository.save(newsletter);
            });
  }

  /**
   * 특정 페이지 실패로 사용자 선택을 기다리는 PAUSED 상태로 전환한다.
   *
   * <p>PROCESSING 상태일 때만 전환한다. 파이프라인이 도는 사이 언어 변경 등으로 이미 FAILED가 된 문서를 PAUSED로 되살리지 않기 위함이다.
   *
   * @return PAUSED로 전환했으면 true
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean markPaused(
      Long newsletterId,
      UUID runId,
      int pausedPageNo,
      NewsletterPausedStage pausedStage,
      NewsletterPausedReason pausedReason,
      OffsetDateTime pausedAt,
      String ocrText,
      String originalText) {
    return findCurrentRunForUpdate(newsletterId, runId)
        .map(
            newsletter -> {
              newsletter.pause(
                  pausedPageNo, pausedStage, pausedReason, pausedAt, ocrText, originalText);
              newsletterRepository.save(newsletter);
              return true;
            })
        .orElse(false);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean saveForCurrentRun(Long newsletterId, UUID runId, Runnable save) {
    return findCurrentRunForUpdate(newsletterId, runId)
        .map(
            newsletter -> {
              save.run();
              return true;
            })
        .orElse(false);
  }

  Optional<Newsletter> findCurrentRunForUpdate(Long newsletterId, UUID runId) {
    return newsletterRepository
        .findByIdForUpdate(newsletterId)
        .filter(newsletter -> newsletter.getStatus() == NewsletterStatus.PROCESSING)
        .filter(newsletter -> runId != null && runId.equals(newsletter.getProcessingRunId()));
  }

  private void scheduleAnalysisCompletedNotification(Newsletter newsletter) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              createAnalysisCompletedNotificationSafely(newsletter);
            }
          });
      return;
    }
    createAnalysisCompletedNotificationSafely(newsletter);
  }

  private void createAnalysisCompletedNotificationSafely(Newsletter newsletter) {
    try {
      createAnalysisCompletedNotificationInNewTransaction(newsletter);
    } catch (Exception ex) {
      log.warn(
          "[Pipeline] 분석 완료 알림 생성 실패. newsletterId={}, error={}",
          newsletter.getId(),
          ex.getMessage(),
          ex);
    }
  }

  private void createAnalysisCompletedNotificationInNewTransaction(Newsletter newsletter) {
    TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
    transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    // afterCommit 콜백 안에서는 기존 트랜잭션 리소스가 남아 알림 저장과 이벤트 커밋 경계가 꼬일 수 있습니다.
    transactionTemplate.executeWithoutResult(
        status -> createAnalysisCompletedNotification(newsletter));
  }

  private void createAnalysisCompletedNotification(Newsletter newsletter) {
    Long childId = resolveChildId(newsletter);
    notificationService.createNotification(
        newsletter.getUserId(),
        new NotificationCreateCommand(
            NotificationType.NEWSLETTER_ANALYSIS,
            "새 가정통신문 분석 완료",
            newsletter.getTitle() != null && !newsletter.getTitle().isBlank()
                ? newsletter.getTitle() + " 분석이 완료되었어요"
                : "가정통신문 분석이 완료되었어요",
            Map.of(
                "newsletterId",
                newsletter.getId(),
                "childName",
                newsletter.getChildName() != null ? newsletter.getChildName() : ""),
            NotificationTemplateKey.NEWSLETTER_ANALYSIS,
            Map.of(
                "newsletterTitle",
                newsletter.getTitle() != null ? newsletter.getTitle() : "",
                "newsletterTitleI18n",
                newsletter.getTitleI18n() != null ? newsletter.getTitleI18n() : Map.of()),
            "newsletter-analysis:" + newsletter.getId(),
            NotificationLevel.IMPORTANT,
            childId,
            newsletter.getChildName()));
  }

  private Long resolveChildId(Newsletter newsletter) {
    if (newsletter.getChildName() == null || newsletter.getChildName().isBlank()) {
      return null;
    }
    return childRepository
        .findFirstByUserIdAndNameAndDeletedAtIsNull(
            newsletter.getUserId(), newsletter.getChildName())
        .map(child -> child.getId())
        .orElse(null);
  }
}
