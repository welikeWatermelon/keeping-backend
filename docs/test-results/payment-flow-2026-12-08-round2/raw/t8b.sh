#!/bin/bash
source /tmp/pft2/lib.sh
ST(){ SQL payment_service -N -e "SELECT intent_id,status,retry_count,IFNULL(HEX(recovery_note),'-'),IFNULL(recovered_at,'-') FROM payment_intent WHERE intent_id=$1;"; }
echo "===== T8-B (UNCERTAIN 직후 monolith 중단 → 재시작)"; echo "[T8B-PRE] balance=$(bal)"
mkintent T8B; I=$(cat T8B_intent.txt); IID=$(SQL payment_service -N -e "SELECT MAX(intent_id) FROM payment_intent;"); echo "intent=$I id=$IID"
# 복구 tick(…8.3s) 직후로 맞춤: 초 끝자리 9가 될 때까지 대기
while [ $(( $(date +%-S) % 10 )) -ne 9 ]; do sleep 0.2; done
call T8B_approve POST "$Q/payments/$I/approve" CUSTOMER "$(uuid)" '{"pin": "123456"}' 30
echo "[T8B-5] 직후: $(ST $IID) / balance=$(bal)"
echo "[T8B-3] monolith stop at $(date +%T.%3N)"; docker stop -t 5 keeping-monolith; echo "stopped at $(date +%T.%3N): $(ST $IID)"
for i in 1 2 3; do sleep 10; echo "  down+$((i*10))s $(ST $IID)"; done
echo "[T8B-7] monolith start at $(date +%T)"; docker start keeping-monolith
for i in $(seq 1 18); do sleep 10; h=$(curl -s -m 3 localhost:8080/actuator/health | python3 -c "import sys,json; print(json.load(sys.stdin).get('status'))" 2>/dev/null || echo DOWN); echo "  [$i] $(date +%T) monolith=$h  $(ST $IID)"; [ "$h" = UP ] && break; done
for i in $(seq 1 6); do sleep 5; s=$(ST $IID); echo "  after-up +$((i*5))s $s"; echo "$s" | grep -qE "UNCERTAIN|PENDING" || break; done
echo "[T8B-9] final $(ST $IID) / balance=$(bal)"
echo "[T8B-10]"; docker logs keeping-qr-service --since 6m 2>&1 | grep -iE "intentId=$IID|복구 대상|Recovery.*Fallback|RECOVERY|max_retry|선점|환불" | cut -c1-24,95-300 | tail -40
SQL ssafy_fintech_db -e "SELECT transaction_id, transaction_type, amount, created_at FROM transactions ORDER BY transaction_id DESC LIMIT 3;"
echo T8B_DONE
