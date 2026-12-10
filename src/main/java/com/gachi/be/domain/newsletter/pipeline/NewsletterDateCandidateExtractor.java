package com.gachi.be.domain.newsletter.pipeline;

import com.gachi.be.domain.newsletter.entity.enums.DateCandidateExtractionType;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** OCR 정제 이후 텍스트에서 명시적 단일 날짜 후보를 추출하고 표준 날짜로 정규화합니다. */
@Component
public class NewsletterDateCandidateExtractor {

  private final Clock clock;

  private static final Pattern FULL_DATE_PATTERN =
      Pattern.compile(
          "(?<year>(?:19|20)\\d{2})\\s*(?:\\uB144|[./-])\\s*"
              + "(?<month>1[0-2]|0?[1-9])\\s*(?:\\uC6D4|[./-])\\s*"
              + "(?<day>[12]\\d|3[01]|0?[1-9])\\s*\\uC77C?(?!\\d)");
  private static final Pattern KOREAN_MONTH_DAY_PATTERN =
      Pattern.compile(
          "(?<!\\d)(?<month>1[0-2]|0?[1-9])\\s*\\uC6D4\\s*"
              + "(?<day>[12]\\d|3[01]|0?[1-9])\\s*\\uC77C(?!\\d)");
  private static final Pattern SLASH_MONTH_DAY_PATTERN =
      Pattern.compile("(?<!\\d)(?<month>1[0-2]|0?[1-9])/(?<day>[12]\\d|3[01]|0?[1-9])(?![0-9/])");
  private static final Pattern DOT_MONTH_DAY_PATTERN =
      Pattern.compile(
          "(?<![\\d.])(?<month>1[0-2]|0?[1-9])\\s*\\.\\s*"
              + "(?<day>[12]\\d|3[01]|0?[1-9])\\s*\\.?(?!\\d)");
  private static final Pattern WEEKDAY_PATTERN =
      Pattern.compile("^\\s*(?:\\(([월화수목금토일])\\)|([월화수목금토일])요일(?![가-힣]))");

  public NewsletterDateCandidateExtractor(Clock clock) {
    this.clock = clock;
  }

  /**
   * 날짜 후보를 추출합니다.
   *
   * @param text OCR/번역 파이프라인에서 정제된 가정통신문 텍스트
   * @param referenceDate 이전 호출부와의 호환을 위한 기준일. 연도 추론의 단독 근거로 사용하지 않음
   * @return 문서 등장 순서대로 정렬된 날짜 후보 목록
   */
  public List<ExtractedDateCandidate> extract(String text, LocalDate referenceDate) {
    if (text == null || text.isBlank()) {
      return List.of();
    }

    // 기준일은 보존하되 문서 내부 근거가 없는 날짜에 업로드 연도를 붙이지 않는다.
    List<ExtractedDateCandidate> candidates = new ArrayList<>();

    collectFullDateCandidates(text, candidates);
    List<LocalDate> explicitDates =
        candidates.stream().map(ExtractedDateCandidate::normalizedDate).toList();
    collectYearlessDateCandidates(text, explicitDates, KOREAN_MONTH_DAY_PATTERN, candidates);
    collectYearlessDateCandidates(text, explicitDates, SLASH_MONTH_DAY_PATTERN, candidates);
    collectYearlessDateCandidates(text, explicitDates, DOT_MONTH_DAY_PATTERN, candidates);

    return candidates.stream()
        .sorted(Comparator.comparingInt(ExtractedDateCandidate::startOffset))
        .toList();
  }

  private void collectFullDateCandidates(String text, List<ExtractedDateCandidate> candidates) {
    Matcher matcher = FULL_DATE_PATTERN.matcher(text);
    while (matcher.find()) {
      LocalDate date =
          parseDate(matcher.group("year"), matcher.group("month"), matcher.group("day"));
      addCandidate(
          candidates,
          text,
          matcher.start(),
          matcher.end(),
          date,
          DateCandidateExtractionType.REGEX);
    }
  }

  private void collectYearlessDateCandidates(
      String text,
      List<LocalDate> explicitDates,
      Pattern pattern,
      List<ExtractedDateCandidate> candidates) {
    Matcher matcher = pattern.matcher(text);
    while (matcher.find()) {
      LocalDate date = resolveYearlessDate(text, matcher, explicitDates);
      if (parseDate("2000", matcher.group("month"), matcher.group("day")) != null) {
        addCandidate(
            candidates,
            text,
            matcher.start(),
            matcher.end(),
            date,
            DateCandidateExtractionType.REGEX,
            true);
      }
    }
  }

  private LocalDate resolveYearlessDate(
      String text, Matcher matcher, List<LocalDate> explicitDates) {
    int month = Integer.parseInt(matcher.group("month"));
    int day = Integer.parseInt(matcher.group("day"));
    Set<Integer> years = new TreeSet<>();
    for (LocalDate explicitDate : explicitDates) {
      years.add(explicitDate.getYear() - 1);
      years.add(explicitDate.getYear());
      years.add(explicitDate.getYear() + 1);
    }
    Matcher weekdayMatcher = WEEKDAY_PATTERN.matcher(text.substring(matcher.end()));
    DayOfWeek weekday =
        weekdayMatcher.find()
            ? parseWeekday(
                weekdayMatcher.group(1) != null ? weekdayMatcher.group(1) : weekdayMatcher.group(2))
            : null;
    List<LocalDate> possibleDates =
        years.stream()
            .map(
                year -> parseDate(String.valueOf(year), String.valueOf(month), String.valueOf(day)))
            .filter(date -> date != null && (weekday == null || date.getDayOfWeek() == weekday))
            .toList();
    if (possibleDates.isEmpty()) {
      return null;
    }
    long distance =
        possibleDates.stream()
            .mapToLong(date -> distanceToClosest(date, explicitDates))
            .min()
            .orElse(Long.MAX_VALUE);
    if (distance > 180) {
      return null;
    }
    List<LocalDate> closestDates =
        possibleDates.stream()
            .filter(date -> distanceToClosest(date, explicitDates) == distance)
            .toList();
    return closestDates.size() == 1 ? closestDates.get(0) : null;
  }

  private long distanceToClosest(LocalDate date, List<LocalDate> explicitDates) {
    return explicitDates.stream()
        .mapToLong(explicit -> Math.abs(java.time.temporal.ChronoUnit.DAYS.between(explicit, date)))
        .min()
        .orElse(Long.MAX_VALUE);
  }

  private DayOfWeek parseWeekday(String weekday) {
    return switch (weekday) {
      case "월" -> DayOfWeek.MONDAY;
      case "화" -> DayOfWeek.TUESDAY;
      case "수" -> DayOfWeek.WEDNESDAY;
      case "목" -> DayOfWeek.THURSDAY;
      case "금" -> DayOfWeek.FRIDAY;
      case "토" -> DayOfWeek.SATURDAY;
      default -> DayOfWeek.SUNDAY;
    };
  }

  private LocalDate parseDate(String year, String month, String day) {
    try {
      return LocalDate.of(Integer.parseInt(year), Integer.parseInt(month), Integer.parseInt(day));
    } catch (DateTimeException | NumberFormatException e) {
      return null;
    }
  }

  private void addCandidate(
      List<ExtractedDateCandidate> candidates,
      String text,
      int startOffset,
      int endOffset,
      LocalDate normalizedDate,
      DateCandidateExtractionType extractionType) {
    addCandidate(candidates, text, startOffset, endOffset, normalizedDate, extractionType, false);
  }

  private void addCandidate(
      List<ExtractedDateCandidate> candidates,
      String text,
      int startOffset,
      int endOffset,
      LocalDate normalizedDate,
      DateCandidateExtractionType extractionType,
      boolean allowUnresolved) {
    if ((normalizedDate == null && !allowUnresolved)
        || hasOverlap(candidates, startOffset, endOffset)) {
      return;
    }

    candidates.add(
        new ExtractedDateCandidate(
            text.substring(startOffset, endOffset),
            normalizedDate,
            startOffset,
            endOffset,
            extractionType));
  }

  private boolean hasOverlap(
      List<ExtractedDateCandidate> candidates, int startOffset, int endOffset) {
    return candidates.stream()
        .anyMatch(
            candidate ->
                startOffset < candidate.endOffset() && endOffset > candidate.startOffset());
  }

  public record ExtractedDateCandidate(
      String originalText,
      LocalDate normalizedDate,
      int startOffset,
      int endOffset,
      DateCandidateExtractionType extractionType) {}
}
