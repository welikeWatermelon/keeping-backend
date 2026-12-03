package com.ssafy.keeping.domain.internal.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PreemptRequest {
  private Long customerId;
  private Long walletId;
  private Long storeId;
  private String captureKeyUuid;
}
