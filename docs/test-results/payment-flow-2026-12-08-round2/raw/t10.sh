#!/bin/bash
source /tmp/pft2/lib.sh
cbline(){ curl -s -m 2 localhost:8081/actuator/prometheus | python3 -c "
import sys,re
st='?';d={}
for l in sys.stdin:
  if 'name=\"walletClient\"' not in l or l.startswith('#'): continue
  v=float(l.rsplit(' ',1)[1]); k=re.search(r'kind=\"(\w+)\"',l); s=re.search(r'state=\"(\w+)\"',l)
  if l.startswith('resilience4j_circuitbreaker_state') and v==1.0: st=s.group(1)
  elif l.startswith('resilience4j_circuitbreaker_buffered_calls'): d['buf_'+k.group(1)]=int(v)
  elif l.startswith('resilience4j_circuitbreaker_not_permitted_calls_total'): d['notperm']=int(v)
print(st,' '.join(f'{a}={b}' for a,b in sorted(d.items())))"; }
monitor(){ local last=""; while [ ! -f /tmp/pft2/t10.stop ]; do c=$(cbline); s=${c%% *}; [ "$s" != "$last" ] && echo "$(date +%T.%3N) STATE=$c" >> /tmp/pft2/t10_cb.log; last=$s; sleep 1; done; }
pay(){ local n=$1; mkintent $n >/dev/null; local i=$(cat ${n}_intent.txt); local t0=$(date +%s%N)
  call $n POST "$Q/payments/$i/approve" CUSTOMER "$(uuid)" '{"pin": "123456"}' 15 >/dev/null
  echo "$(date +%T) $n HTTP $(cat $n.code) $(( ($(date +%s%N)-t0)/1000000 ))ms $(python3 -c "import json;print(json.load(open('$n.json')).get('message',''))" 2>/dev/null) | CB=$(cbline)"; }
rm -f /tmp/pft2/t10.stop /tmp/pft2/t10_cb.log
echo "===== T10"; echo "[T10-PRE] balance=$(bal) CB=$(cbline)"
monitor & MON=$!
# 장애 주입: wallet 1 잔액 행 잠금 (최대 60초)
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db -N -e "SELECT CONNECTION_ID(); START TRANSACTION; SELECT balance FROM wallet_store_balances WHERE wallet_id=1 AND store_id=1 FOR UPDATE; SELECT SLEEP(60); COMMIT;" > /tmp/pft2/lock.out 2>/dev/null &
sleep 1; LOCKID=$(head -1 /tmp/pft2/lock.out); L0=$(date +%s); echo "[T10-2] $(date +%T) row lock held (conn=$LOCKID)"
echo "[T10-3] 연속 approve"
n=0; opened=0; after=0
while :; do n=$((n+1)); pay T10_f$n
  cbline | grep -q "^open" && { [ $opened -eq 0 ] && { opened=$(date +%s); echo "  >>> CB OPEN 감지 $(date +%T)"; }; after=$((after+1)); }
  [ $after -ge 3 ] && break; [ $(( $(date +%s)-L0 )) -ge 38 ] && { echo "  (38초 경과 — 락 해제)"; break; }; [ $n -ge 20 ] && break
done
SQL -e "KILL $LOCKID;"; echo "[T10-5] $(date +%T) row lock released"
[ $opened -eq 0 ] && opened=$(date +%s)
w=$(( 42 - ($(date +%s)-opened) )); [ $w -gt 0 ] && { echo "[T10-6] waitDuration 대기 ${w}s"; sleep $w; }
echo "[T10-6] HALF_OPEN 시험 호출"
for k in $(seq 1 12); do pay T10_h$k; cbline | grep -q "^closed" && { echo "  >>> CB CLOSED 복귀 $(date +%T)"; break; }; done
touch /tmp/pft2/t10.stop; wait $MON
echo "[T10-7] CB timeline:"; cat /tmp/pft2/t10_cb.log
echo "[T10-logs]"; docker logs keeping-qr-service --since 5m 2>&1 | grep -E "서킷브레이커|CallNotPermitted|not permit" | cut -c1-24,95-240 | head
echo "balance(now)=$(bal)"; echo T10_DONE
