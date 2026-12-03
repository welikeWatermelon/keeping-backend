// 커넥션 풀 실환경 부하테스트 (k6)
//
// 대상: qr-service 백도어 엔드포인트 (실제 ACL → 풀링 RestClient → WireMock monolith)
// 사용:
//   k6 run k6-pool.js                                  // 기본: /loadtest/pool/payment
//   k6 run -e TARGET=/loadtest/pool/capture k6-pool.js // capture(write 풀)만 집중
//   k6 run -e TARGET=/loadtest/pool/balance k6-pool.js // 비캐시 read 풀
//   k6 run -e BASE=http://localhost:8081 -e PEAK=3000 k6-pool.js
//
// 핵심: ramping-arrival-rate 로 "목표 TPS"를 강제 주입한다(응답이 느려도 TPS 유지 → 연결 압박 ↑).

import http from 'k6/http';
import { check } from 'k6';

const BASE = __ENV.BASE || 'http://localhost:8081';
const TARGET = __ENV.TARGET || '/loadtest/pool/payment';
const PEAK = parseInt(__ENV.PEAK || '2000', 10); // 피크 TPS

export const options = {
  scenarios: {
    rampingTps: {
      executor: 'ramping-arrival-rate',
      startRate: 100,
      timeUnit: '1s',
      preAllocatedVUs: 300,
      maxVUs: 2000,
      stages: [
        { target: 500,  duration: '30s' }, // 워밍업
        { target: PEAK, duration: '30s' }, // 피크까지 상승
        { target: PEAK, duration: '60s' }, // 피크 유지(여기서 풀 차이가 드러남)
      ],
    },
  },
  thresholds: {
    // 참고용 — 풀 OFF에서 깨질 수 있음(그게 포인트)
    http_req_failed: ['rate<0.01'],
    http_req_duration: ['p(95)<1000'],
  },
};

export default function () {
  const res = http.get(`${BASE}${TARGET}`);
  check(res, {
    'status 200': (r) => r.status === 200,
  });
}
