#!/bin/bash
eval "$(sed -n '/^source/,/^rm -f/p' /tmp/pft2/t10.sh | grep -v '^rm -f')"
rm -f /tmp/pft2/t10.stop /tmp/pft2/t10_cb.log
echo "===== T10-B (50ms 타임아웃, 계획서 방식)"; echo "[PRE] balance=$(bal) CB=$(cbline)"
monitor & MON=$!
for n in $(seq 1 12); do pay T10B_$n; done
echo "[CB] $(cbline)"
echo "[wait] HALF_OPEN 자동 전이 관찰 50s"; sleep 50
echo "[after 50s] $(cbline)"
for n in 1 2 3; do pay T10B_h$n; done
sleep 3; echo "[final] $(cbline)"
touch /tmp/pft2/t10.stop; wait $MON
echo "[timeline]"; cat /tmp/pft2/t10_cb.log
echo "[logs]"; docker logs keeping-qr-service --since 3m 2>&1 | grep -E "서킷브레이커 OPEN|CallNotPermitted|does not permit" | cut -c1-24,95-260 | head -8
echo "[customerClient CB]"; curl -s localhost:8081/actuator/prometheus | grep -E '^resilience4j_circuitbreaker_(state|calls_seconds_count)\{.*customerClient' | grep -vE " 0(\.0)?$"
echo T10B_DONE
