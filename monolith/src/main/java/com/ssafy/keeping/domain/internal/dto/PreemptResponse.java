package com.ssafy.keeping.domain.internal.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PreemptResponse {
  private boolean preempted;
  private String existingStatus;
  private Long transactionId;

  public static PreemptResponse preempted() {
    return PreemptResponse.builder().preempted(true).build();
  }

  public static PreemptResponse alreadyExists(String status, Long transactionId) {
    return PreemptResponse.builder()
        .preempted(false)
        .existingStatus(status)
        .transactionId(transactionId)
        .build();
  }
}
