package com.gachi.be.domain.newsletter.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gachi.be.domain.calendar.dto.CalendarPreviewEvent;
import com.gachi.be.domain.calendar.service.CalendarPreviewRedisService;
import com.gachi.be.domain.checklist.entity.Checklist;
import com.gachi.be.domain.checklist.repository.ChecklistRepository;
import com.gachi.be.domain.newsletter.entity.Newsletter;
import com.gachi.be.domain.newsletter.entity.NewsletterDateCandidate;
import com.gachi.be.domain.newsletter.entity.enums.DateCandidateExtractionType;
import com.gachi.be.domain.newsletter.entity.enums.NewsletterStatus;
import com.gachi.be.domain.newsletter.pipeline.AiNewsletterClient.AnalysisResponse;
import com.gachi.be.domain.newsletter.pipeline.AiNewsletterClient.ConversationTopicItem;
import com.gachi.be.domain.newsletter.pipeline.AiNewsletterClient.DocumentSource;
import com.gachi.be.domain.newsletter.pipeline.AiNewsletterClient.ExtractedItem;
import com.gachi.be.domain.newsletter.pipeline.AiNewsletterClient.RefineFieldResponse;
import com.gachi.be.domain.newsletter.pipeline.AiNewsletterClient.RefineTranslationResponse;
import com.gachi.be.domain.newsletter.pipeline.NewsletterAiAnalyzer.AiAnalysisResult;
import com.gachi.be.domain.newsletter.repository.ConversationTopicRepository;
import com.gachi.be.domain.newsletter.repository.NewsletterRepository;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class NewsletterAiAnalyzerTest {

  private static final UUID RUN_ID = UUID.randomUUID();

  @Mock private NewsletterPipelineStatusService statusService;
  @Mock private AiNewsletterClient aiNewsletterClient;
  @Mock private ChecklistRepository checklistRepository;
  @Mock private CalendarPreviewRedisService calendarPreviewRedisService;
  @Mock private NewsletterRepository newsletterRepository;
  @Mock private ConversationTopicRepository conversationTopicRepository;
  @Mock private PapagoTranslateClient papagoTranslateClient;

  @Captor private ArgumentCaptor<List<Checklist>> checklistsCaptor;
  @Captor private ArgumentCaptor<List<CalendarPreviewEvent>> previewEventsCaptor;
  @Captor private ArgumentCaptor<List<DocumentSource>> documentsCaptor;

  @Captor
  private ArgumentCaptor<List<com.gachi.be.domain.newsletter.entity.ConversationTopic>>
      conversationTopicsCaptor;

  @InjectMocks private NewsletterAiAnalyzer newsletterAiAnalyzer;

  @org.junit.jupiter.api.BeforeEach
  void allowCurrentRunToSave() {
    when(statusService.saveForCurrentRun(any(), eq(RUN_ID), any()))
        .thenAnswer(
            invocation -> {
              invocation.getArgument(2, Runnable.class).run();
              return true;
            });
  }

  @Test
  void analyzeUsesAiTitleSummaryAndSavesItems() {
    Long newsletterId = 10L;
    Newsletter newsletter =
        Newsletter.builder()
            .userId(20L)
            .fileKey("newsletter.pdf")
            .fileHash("hash")
            .status(NewsletterStatus.PROCESSING)
            .language("KO")
            .build();

    ExtractedItem item =
        new ExtractedItem(
            "reminder",
            "준비물 확인",
            null,
            "2026-05-25",
            "Asia/Seoul",
            "체육복을 준비해 주세요.",
            "confirmed",
            0.91,
            false,
            null,
            List.of(new AiNewsletterClient.ChecklistItemDto("준비물 확인", "체육복을 준비해 주세요.")));

    when(newsletterRepository.findById(newsletterId)).thenReturn(Optional.of(newsletter));
    when(aiNewsletterClient.analyze("원문", "번역문", "KO", List.of(), List.of()))
        .thenReturn(
            new AnalysisResponse(
                "AI 제목",
                Map.of(" us ", " AI English title "),
                "AI 요약",
                List.of(item),
                List.of(),
                Map.of()));
    when(checklistRepository.saveAll(anyList()))
        .thenAnswer(
            invocation -> {
              List<Checklist> checklists = invocation.getArgument(0);
              ReflectionTestUtils.setField(checklists.get(0), "id", 501L);
              return checklists;
            });

    AiAnalysisResult result =
        newsletterAiAnalyzer.analyze(newsletterId, RUN_ID, "원문", "번역문", "KO", List.of());

    assertThat(result.title()).isEqualTo("AI 제목");
    assertThat(result.titleI18n()).containsEntry("US", "AI English title");
    assertThat(result.summary()).isEqualTo("AI 요약");

    verify(checklistRepository).saveAll(checklistsCaptor.capture());

    List<Checklist> savedItems = checklistsCaptor.getValue();
    assertThat(savedItems).hasSize(1);
    assertThat(savedItems.get(0).getNewsletterId()).isEqualTo(newsletterId);
    assertThat(savedItems.get(0).getUserId()).isEqualTo(20L);
    assertThat(savedItems.get(0).getContent()).isEqualTo("준비물 확인");
    assertThat(savedItems.get(0).getDetail()).isEqualTo("체육복을 준비해 주세요.");
    assertThat(savedItems.get(0).getTargetDate()).isNull();
    assertThat(savedItems.get(0).getTargetDateLabel()).isNull();
    verify(calendarPreviewRedisService)
        .savePreview(eq(newsletterId), previewEventsCaptor.capture());
    List<CalendarPreviewEvent> previewEvents = previewEventsCaptor.getValue();
    assertThat(previewEvents).hasSize(1);
    assertThat(previewEvents.get(0).tempEventId()).isEqualTo("ai_evt_1");
    assertThat(previewEvents.get(0).title()).isEqualTo("준비물 확인");
    assertThat(previewEvents.get(0).extractedDate()).isEqualTo("2026-05-25");
    assertThat(previewEvents.get(0).isDateExtracted()).isTrue();
    assertThat(previewEvents.get(0).checklistIds()).containsExactly(501L);

    verify(papagoTranslateClient, never()).translate(anyString(), anyString());
    verify(aiNewsletterClient, never()).refineTranslation(anyString(), anyString(), anyList());
  }

  @Test
  void analyzePreservesScheduleEndAndDeadlinePeriodStartInPreview() {
    Long newsletterId = 31L;
    Newsletter newsletter =
        Newsletter.builder()
            .userId(41L)
            .fileKey("newsletter.pdf")
            .fileHash("hash")
            .status(NewsletterStatus.PROCESSING)
            .language("KO")
            .build();
    ExtractedItem schedule =
        new ExtractedItem(
            "schedule",
            "행사",
            Map.of(),
            null,
            "2026-09-18T11:00:00",
            "2026-09-18T14:00:00",
            null,
            "Asia/Seoul",
            "9월 18일 11:00~14:00 행사",
            "confirmed",
            0.9,
            false,
            null,
            List.of());
    ExtractedItem deadline =
        new ExtractedItem(
            "deadline",
            "신청 마감",
            Map.of(),
            null,
            "2026-09-28T18:00:00",
            null,
            "2026-09-10T10:00:00",
            "Asia/Seoul",
            "9월 10일 접수 시작, 28일 마감",
            "confirmed",
            0.9,
            false,
            null,
            List.of());
    when(newsletterRepository.findById(newsletterId)).thenReturn(Optional.of(newsletter));
    when(aiNewsletterClient.analyze("원문", "번역문", "KO", List.of(), List.of()))
        .thenReturn(
            new AnalysisResponse("제목", "요약", List.of(schedule, deadline), List.of(), Map.of()));

    newsletterAiAnalyzer.analyze(newsletterId, RUN_ID, "원문", "번역문", "KO", List.of());

    verify(calendarPreviewRedisService)
        .savePreview(eq(newsletterId), previewEventsCaptor.capture());
    List<CalendarPreviewEvent> previews = previewEventsCaptor.getValue();
    assertThat(previews).hasSize(2);
    assertThat(previews.get(0).startAt()).isEqualTo("2026-09-18T11:00+09:00");
    assertThat(previews.get(0).endAt()).isEqualTo("2026-09-18T14:00+09:00");
    assertThat(previews.get(0).allDay()).isFalse();
    assertThat(previews.get(1).startAt()).isEqualTo("2026-09-28T18:00+09:00");
    assertThat(previews.get(1).periodStartAt()).isEqualTo("2026-09-10T10:00+09:00");
    assertThat(previews.get(1).endAt()).isNull();
  }

  @Test
  void analyzeKeepsAmbiguousDateForUserCorrection() {
    Long newsletterId = 14L;
    Newsletter newsletter =
        Newsletter.builder()
            .userId(24L)
            .fileKey("newsletter.pdf")
            .fileHash("hash")
            .status(NewsletterStatus.PROCESSING)
            .language("KO")
            .build();
    newsletter.replaceDateCandidates(
        List.of(
            new NewsletterDateCandidate("5월 10일", null, 0, 6, DateCandidateExtractionType.REGEX)));

    ExtractedItem item =
        new ExtractedItem(
            "deadline",
            "신청서 제출",
            null,
            "2026-05-25",
            "Asia/Seoul",
            "5월 10일까지 신청서를 제출해 주세요.",
            "ambiguous",
            0.7,
            true,
            "제출일을 확인해 주세요.",
            List.of());

    when(newsletterRepository.findById(newsletterId)).thenReturn(Optional.of(newsletter));
    when(aiNewsletterClient.analyze("원문", "번역문", "KO", newsletter.getDateCandidates(), List.of()))
        .thenReturn(new AnalysisResponse("AI 제목", "AI 요약", List.of(item), List.of(), Map.of()));
    newsletterAiAnalyzer.analyze(newsletterId, RUN_ID, "원문", "번역문", "KO", List.of());

    verify(calendarPreviewRedisService)
        .savePreview(eq(newsletterId), previewEventsCaptor.capture());
    CalendarPreviewEvent preview = previewEventsCaptor.getValue().get(0);
    assertThat(preview.title()).isEqualTo("신청서 제출");
    assertThat(preview.extractedDate()).isNull();
    assertThat(preview.startAt()).isNull();
    assertThat(preview.isDateExtracted()).isFalse();
    assertThat(preview.sourceDateText()).isEqualTo("5월 10일");
    assertThat(preview.evidenceText()).isEqualTo("5월 10일까지 신청서를 제출해 주세요.");
    assertThat(preview.confirmationQuestion()).isEqualTo("제출일을 확인해 주세요.");
  }

  @Test
  void analyzeContinuesWhenCalendarPreviewSaveFails() {
    Long newsletterId = 15L;
    Newsletter newsletter =
        Newsletter.builder()
            .userId(25L)
            .fileKey("newsletter.pdf")
            .fileHash("hash")
            .status(NewsletterStatus.PROCESSING)
            .language("KO")
            .build();

    ExtractedItem item =
        new ExtractedItem(
            "schedule",
            "현장학습 참석",
            null,
            "2026-05-25",
            "Asia/Seoul",
            "5월 25일 현장학습에 참석합니다.",
            "confirmed",
            0.9,
            false,
            null,
            List.of(new AiNewsletterClient.ChecklistItemDto("도시락 준비하기", "현장학습 당일 도시락을 준비해 주세요.")));

    when(newsletterRepository.findById(newsletterId)).thenReturn(Optional.of(newsletter));
    when(aiNewsletterClient.analyze("원문", "번역문", "KO", List.of(), List.of()))
        .thenReturn(new AnalysisResponse("AI 제목", "AI 요약", List.of(item), List.of(), Map.of()));
    when(checklistRepository.saveAll(anyList()))
        .thenAnswer(
            invocation -> {
              List<Checklist> checklists = invocation.getArgument(0);
              ReflectionTestUtils.setField(checklists.get(0), "id", 502L);
              return checklists;
            });
    doThrow(new RuntimeException("Redis down"))
        .when(calendarPreviewRedisService)
        .savePreview(eq(newsletterId), anyList());

    AiAnalysisResult result =
        newsletterAiAnalyzer.analyze(newsletterId, RUN_ID, "원문", "번역문", "KO", List.of());

    assertThat(result.title()).isEqualTo("AI 제목");
    assertThat(result.summary()).isEqualTo("AI 요약");
    verify(checklistRepository).saveAll(anyList());
  }

  @Test
  void analyzeFallsBackWhenAiTitleSummaryAreBlank() {
    Long newsletterId = 11L;
    Newsletter newsletter =
        Newsletter.builder()
            .userId(21L)
            .fileKey("newsletter.pdf")
            .fileHash("hash")
            .status(NewsletterStatus.PROCESSING)
            .language("KO")
            .build();

    when(newsletterRepository.findById(newsletterId)).thenReturn(Optional.of(newsletter));
    when(aiNewsletterClient.analyze("가정통신문 제목\n본문입니다.", "번역 요약 대상", "KO", List.of(), List.of()))
        .thenReturn(new AnalysisResponse("  ", "  ", List.of(), List.of(), Map.of()));

    AiAnalysisResult result =
        newsletterAiAnalyzer.analyze(
            newsletterId, RUN_ID, "가정통신문 제목\n본문입니다.", "번역 요약 대상", "KO", List.of());

    assertThat(result.title()).isEqualTo("가정통신문 제목");
    assertThat(result.summary()).isEqualTo("번역 요약 대상");
    verify(checklistRepository, org.mockito.Mockito.never()).saveAll(anyList());
  }

  @Test
  void analyzeFallsBackOnlySummaryWhenAiSummaryIsBlank() {
    Long newsletterId = 12L;
    Newsletter newsletter =
        Newsletter.builder()
            .userId(22L)
            .fileKey("newsletter.pdf")
            .fileHash("hash")
            .status(NewsletterStatus.PROCESSING)
            .language("KO")
            .build();

    when(newsletterRepository.findById(newsletterId)).thenReturn(Optional.of(newsletter));
    when(aiNewsletterClient.analyze("원문 제목\n본문입니다.", "번역 요약 대상", "KO", List.of(), List.of()))
        .thenReturn(new AnalysisResponse("AI 제목", " ", List.of(), List.of(), Map.of()));

    AiAnalysisResult result =
        newsletterAiAnalyzer.analyze(
            newsletterId, RUN_ID, "원문 제목\n본문입니다.", "번역 요약 대상", "KO", List.of());

    assertThat(result.title()).isEqualTo("AI 제목");
    assertThat(result.summary()).isEqualTo("번역 요약 대상");
    verify(checklistRepository, org.mockito.Mockito.never()).saveAll(anyList());
  }

  @Test
  void analyzeFallsBackOnlyTitleWhenAiTitleIsBlank() {
    Long newsletterId = 13L;
    Newsletter newsletter =
        Newsletter.builder()
            .userId(23L)
            .fileKey("newsletter.pdf")
            .fileHash("hash")
            .status(NewsletterStatus.PROCESSING)
            .language("KO")
            .build();

    when(newsletterRepository.findById(newsletterId)).thenReturn(Optional.of(newsletter));
    when(aiNewsletterClient.analyze("원문 제목\n본문입니다.", "번역 요약 대상", "KO", List.of(), List.of()))
        .thenReturn(new AnalysisResponse("", "AI 요약", List.of(), List.of(), Map.of()));

    AiAnalysisResult result =
        newsletterAiAnalyzer.analyze(
            newsletterId, RUN_ID, "원문 제목\n본문입니다.", "번역 요약 대상", "KO", List.of());

    assertThat(result.title()).isEqualTo("원문 제목");
    assertThat(result.summary()).isEqualTo("AI 요약");
    verify(checklistRepository, org.mockito.Mockito.never()).saveAll(anyList());
  }

  @Test
  void analyzeTranslatesAndRefinesDisplayTextsForNonKoLanguage() {
    Long newsletterId = 30L;
    Newsletter newsletter =
        Newsletter.builder()
            .userId(40L)
            .fileKey("newsletter.pdf")
            .fileHash("hash")
            .status(NewsletterStatus.PROCESSING)
            .language("VI")
            .build();

    ExtractedItem item =
        new ExtractedItem(
            "reminder",
            "준비물 확인", // item_0_title (한국어)
            null,
            "2026-05-25",
            "Asia/Seoul",
            "체육복을 준비해 주세요.",
            "confirmed",
            0.91,
            false,
            null,
            List.of(
                new AiNewsletterClient.ChecklistItemDto(
                    "준비물 확인", // item_0_chk_0_content (한국어)
                    "체육복을 준비해 주세요." // item_0_chk_0_detail (한국어)
                    )));

    ConversationTopicItem topic = new ConversationTopicItem("수영장에서 뭐가 제일 기대돼?"); // topic_0 (한국어)

    when(newsletterRepository.findById(newsletterId)).thenReturn(Optional.of(newsletter));
    when(aiNewsletterClient.analyze("원문", "번역문", "VI", List.of(), List.of()))
        .thenReturn(
            new AnalysisResponse(
                "AI 제목", Map.of(), "AI 요약", List.of(item), List.of(topic), Map.of()));

    // 파파고 1차 번역: 한국어 → 베트남어 (간단히 "[VI] " 접두사로 표현)
    when(papagoTranslateClient.translate(org.mockito.ArgumentMatchers.anyString(), eq("VI")))
        .thenAnswer(invocation -> "[VI] " + invocation.getArgument(0));

    // AI 서버 2차 검증: title만 교정하고 나머지는 파파고 번역 그대로 통과
    when(aiNewsletterClient.refineTranslation(
            eq("원문"), eq("VI"), org.mockito.ArgumentMatchers.anyList()))
        .thenReturn(
            new RefineTranslationResponse(
                List.of(new RefineFieldResponse("title", "[VI-검증] AI 제목"))));

    when(checklistRepository.saveAll(anyList()))
        .thenAnswer(
            invocation -> {
              List<Checklist> checklists = invocation.getArgument(0);
              ReflectionTestUtils.setField(checklists.get(0), "id", 601L);
              return checklists;
            });

    AiAnalysisResult result =
        newsletterAiAnalyzer.analyze(newsletterId, RUN_ID, "원문", "번역문", "VI", List.of());

    // title은 2차 검증 결과로 교체됨
    assertThat(result.title()).isEqualTo("[VI-검증] AI 제목");
    // summary는 2차 검증 응답에 없으므로 파파고 1차 번역 결과를 사용
    assertThat(result.summary()).isEqualTo("[VI] AI 요약");

    // 체크리스트 content/detail도 파파고 번역 결과로 저장됨
    verify(checklistRepository).saveAll(checklistsCaptor.capture());
    Checklist savedChecklist = checklistsCaptor.getValue().get(0);
    assertThat(savedChecklist.getContent()).isEqualTo("[VI] 준비물 확인");
    assertThat(savedChecklist.getDetail()).isEqualTo("[VI] 체육복을 준비해 주세요.");

    // 캘린더 preview의 일정 제목도 파파고 번역 결과로 저장됨
    verify(calendarPreviewRedisService)
        .savePreview(eq(newsletterId), previewEventsCaptor.capture());
    assertThat(previewEventsCaptor.getValue().get(0).title()).isEqualTo("[VI] 준비물 확인");

    // 대화 주제도 파파고 번역 결과로 저장됨
    verify(conversationTopicRepository).saveAll(conversationTopicsCaptor.capture());
    assertThat(conversationTopicsCaptor.getValue().get(0).getTopic())
        .isEqualTo("[VI] 수영장에서 뭐가 제일 기대돼?");
  }

  @Test
  void analyzeFallsBackToPapagoWhenRefineTranslationFails() {
    Long newsletterId = 31L;
    Newsletter newsletter =
        Newsletter.builder()
            .userId(41L)
            .fileKey("newsletter.pdf")
            .fileHash("hash")
            .status(NewsletterStatus.PROCESSING)
            .language("VI")
            .build();

    when(newsletterRepository.findById(newsletterId)).thenReturn(Optional.of(newsletter));
    when(aiNewsletterClient.analyze("원문", "번역문", "VI", List.of(), List.of()))
        .thenReturn(new AnalysisResponse("AI 제목", "AI 요약", List.of(), List.of(), Map.of()));

    when(papagoTranslateClient.translate(org.mockito.ArgumentMatchers.anyString(), eq("VI")))
        .thenAnswer(invocation -> "[VI] " + invocation.getArgument(0));

    // 2차 검증 호출이 실패하는 경우
    when(aiNewsletterClient.refineTranslation(
            eq("원문"), eq("VI"), org.mockito.ArgumentMatchers.anyList()))
        .thenThrow(new RuntimeException("AI 서버 오류"));

    AiAnalysisResult result =
        newsletterAiAnalyzer.analyze(newsletterId, RUN_ID, "원문", "번역문", "VI", List.of());

    // 2차 검증 실패 시 파파고 1차 번역 결과를 그대로 사용
    assertThat(result.title()).isEqualTo("[VI] AI 제목");
    assertThat(result.summary()).isEqualTo("[VI] AI 요약");
  }

  // 파이프라인이 넘긴 문서 목록을 누락·재정렬 없이 그대로 클라이언트에 전달하는지 검증
  @Test
  void analyzePassesDocumentsToClientInSameOrder() {
    Long newsletterId = 15L;
    Newsletter newsletter =
        Newsletter.builder()
            .userId(25L)
            .fileKey("newsletters/page1.jpg")
            .fileHash("hash")
            .status(NewsletterStatus.PROCESSING)
            .language("KO")
            .build();
    List<DocumentSource> documents =
        List.of(
            new DocumentSource("newsletters/page1.jpg_processed_uuid-1", "image/png"),
            new DocumentSource("newsletters/page2.pdf", "application/pdf"),
            new DocumentSource("newsletters/page3.jpg_processed_uuid-3", "image/png"));

    when(newsletterRepository.findById(newsletterId)).thenReturn(Optional.of(newsletter));
    when(aiNewsletterClient.analyze(eq("원문"), eq("번역문"), eq("KO"), any(), anyList()))
        .thenReturn(new AnalysisResponse("AI 제목", "AI 요약", List.of(), List.of(), Map.of()));

    newsletterAiAnalyzer.analyze(newsletterId, RUN_ID, "원문", "번역문", "KO", documents);

    verify(aiNewsletterClient)
        .analyze(eq("원문"), eq("번역문"), eq("KO"), any(), documentsCaptor.capture());
    assertThat(documentsCaptor.getValue()).containsExactlyElementsOf(documents);
  }
}
