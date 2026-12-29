package com.gachi.be.domain.newsletter.entity.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum ProcessingStage {
  PREPARING(0, "문서를 준비하고 있어요"),
  OCR(10, "문서의 글자를 인식하고 있어요"),
  TEXT_PROCESSING(40, "원문을 정리하고 날짜를 확인하고 있어요"),
  TRANSLATION(50, "문서를 번역하고 있어요"),
  ANALYSIS(70, "문서 내용을 분석하고 있어요");

  private final int percent;
  private final String message;
}
