package com.gachi.be.domain.newsletter.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import com.gachi.be.domain.newsletter.entity.enums.DateCandidateExtractionType;
import com.gachi.be.domain.newsletter.pipeline.NewsletterDateCandidateExtractor.ExtractedDateCandidate;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;

class NewsletterDateCandidateExtractorTest {

  private final NewsletterDateCandidateExtractor extractor =
      new NewsletterDateCandidateExtractor(
          Clock.fixed(Instant.parse("2026-05-06T00:00:00Z"), ZoneId.of("Asia/Seoul")));
  private final LocalDate referenceDate = LocalDate.of(2026, 5, 6);

  @Test
  void extractsExplicitDateCandidates() {
    String text = "체험학습은 2026-05-15에 진행하며, 신청서는 5월 10일까지 제출해 주세요. 설명회는 5/12입니다.";

    List<ExtractedDateCandidate> candidates = extractor.extract(text, referenceDate);

    assertThat(candidates)
        .extracting(ExtractedDateCandidate::originalText)
        .containsExactly("2026-05-15", "5월 10일", "5/12");
    assertThat(candidates)
        .extracting(ExtractedDateCandidate::normalizedDate)
        .containsExactly(
            LocalDate.of(2026, 5, 15), LocalDate.of(2026, 5, 10), LocalDate.of(2026, 5, 12));
    assertThat(candidates)
        .extracting(ExtractedDateCandidate::extractionType)
        .containsOnly(DateCandidateExtractionType.REGEX);
  }

  @Test
  void doesNotExtractRelativeDateCandidatesInFirstScope() {
    String text = "오늘 안내문을 확인하고 내일까지 회신해 주세요. 다음 주에는 상담 주간을 운영합니다.";

    List<ExtractedDateCandidate> candidates = extractor.extract(text, referenceDate);

    assertThat(candidates).isEmpty();
  }

  @Test
  void doesNotUseUploadYearWithoutDocumentEvidence() {
    String text = "상담은 5/10에 진행됩니다.";

    List<ExtractedDateCandidate> candidates = extractor.extract(text, null);

    assertThat(candidates).hasSize(1);
    assertThat(candidates.get(0).originalText()).isEqualTo("5/10");
    assertThat(candidates.get(0).normalizedDate()).isNull();
    assertThat(text.substring(candidates.get(0).startOffset(), candidates.get(0).endOffset()))
        .isEqualTo("5/10");
  }

  @Test
  void doesNotTreatKoreanWordPrefixAsWeekday() {
    String text = "2026년 5월 1일 안내. 상담은 5월 10일 수업 전에 진행합니다.";

    List<ExtractedDateCandidate> candidates = extractor.extract(text, referenceDate);

    assertThat(candidates.get(1).normalizedDate()).isEqualTo(LocalDate.of(2026, 5, 10));
  }

  @Test
  void recognizesFullWeekdayWithParticleOrParentheses() {
    for (String suffix : List.of("수요일에", "(수요일)")) {
      String text = "2026년 5월 1일 안내. 상담은 5월 10일 " + suffix + " 진행합니다.";

      List<ExtractedDateCandidate> candidates = extractor.extract(text, referenceDate);

      assertThat(candidates.get(1).originalText()).isEqualTo("5월 10일");
      assertThat(candidates.get(1).normalizedDate()).isNull();
    }
  }

  @Test
  void leavesEquidistantYearsUnresolved() {
    String text = "2025-05-01, 2026-05-01, 5/10";

    List<ExtractedDateCandidate> candidates = extractor.extract(text, referenceDate);

    assertThat(candidates).hasSize(3);
    assertThat(candidates.get(2).originalText()).isEqualTo("5/10");
    assertThat(candidates.get(2).normalizedDate()).isNull();
  }

  @Test
  void storesEachDateExpressionAsIndependentCandidate() {
    String text = "2026년 5월 1일 안내. 장학금 신청은 5월 10일 접수 시작, 5월 13일 접수 종료입니다. 동의서는 5월 15일까지 제출해 주세요.";

    List<ExtractedDateCandidate> candidates = extractor.extract(text, referenceDate);

    assertThat(candidates)
        .extracting(ExtractedDateCandidate::originalText)
        .containsExactly("2026년 5월 1일", "5월 10일", "5월 13일", "5월 15일");
    assertThat(candidates)
        .extracting(ExtractedDateCandidate::normalizedDate)
        .containsExactly(
            LocalDate.of(2026, 5, 1),
            LocalDate.of(2026, 5, 10),
            LocalDate.of(2026, 5, 13),
            LocalDate.of(2026, 5, 15));
  }

  @Test
  void returnsEmptyListWhenTextHasNoDateCandidate() {
    String text = "학교생활 안전 수칙을 안내드립니다. 등하교 때 주변을 잘 살펴 주세요.";

    List<ExtractedDateCandidate> candidates = extractor.extract(text, referenceDate);

    assertThat(candidates).isEmpty();
  }

  @Test
  void skipsInvalidCalendarDates() {
    String text = "2월 31일은 실제 달력 날짜가 아니므로 후보로 저장하지 않습니다.";

    List<ExtractedDateCandidate> candidates = extractor.extract(text, referenceDate);

    assertThat(candidates).isEmpty();
  }

  @Test
  void keepsSourceOffsetsForLaterMatching() {
    String text = "2026년 5월 1일 가정통신문 안내\n5월 10일까지 신청서를 제출해 주세요.";

    List<ExtractedDateCandidate> candidates = extractor.extract(text, referenceDate);

    ExtractedDateCandidate candidate = candidates.get(1);
    assertThat(text.substring(candidate.startOffset(), candidate.endOffset()))
        .isEqualTo(candidate.originalText());
  }

  @Test
  void infersPreviousYearFromDocumentDatesAndWeekday() {
    String text =
        "운영 기간: 2026. 01. 12.(월) ~ 2026. 02. 27.(금)\n" + "12월 11일(목)까지 신청서를 제출해 주세요.\n2025. 12. 8.";

    List<ExtractedDateCandidate> candidates = extractor.extract(text, LocalDate.of(2026, 12, 10));

    assertThat(candidates)
        .filteredOn(candidate -> candidate.originalText().contains("12월 11일"))
        .extracting(ExtractedDateCandidate::normalizedDate)
        .containsExactly(LocalDate.of(2025, 12, 11));
  }

  @Test
  void extractsStandaloneDotMonthDayWithDocumentYear() {
    String text = "2026. 11. 1. 안내문. 11. 5.(목) 행사에 참석해 주세요.";

    List<ExtractedDateCandidate> candidates = extractor.extract(text, referenceDate);

    assertThat(candidates)
        .filteredOn(candidate -> candidate.originalText().startsWith("11. 5"))
        .extracting(ExtractedDateCandidate::normalizedDate)
        .containsExactly(LocalDate.of(2026, 11, 5));
  }

  @Test
  void explicitDateIsPreservedForAiWeekdayValidation() {
    String text = "2026. 11. 6.(목) 창의과학대회 안내";

    List<ExtractedDateCandidate> candidates = extractor.extract(text, referenceDate);

    assertThat(candidates)
        .extracting(ExtractedDateCandidate::originalText)
        .containsExactly("2026. 11. 6");
  }
}
