#!/bin/bash
cd /tmp/pft
M="docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU"
Q=http://localhost:8081
H=(-H "Content-Type: application/json")
uuid(){ python3 -c "import uuid; print(uuid.uuid4())"; }
# call NAME METHOD URL ROLE [IDEM] [BODY]  -> saves NAME.json, NAME.code
call(){ local n=$1 m=$2 u=$3 r=$4 k=$5 b=$6; local a=("${H[@]}" -H "X-Test-User-Id: 1" -H "X-Test-User-Role: $r")
  [ -n "$k" ] && a+=(-H "Idempotency-Key: $k"); [ -n "$b" ] && a+=(-d "$b")
  curl -s -o $n.json -w "%{http_code}" -X $m "${a[@]}" "$u" > $n.code; echo "[$n] HTTP $(cat $n.code)"; python3 -m json.tool $n.json 2>/dev/null || cat $n.json; echo; }
j(){ python3 -c "import sys,json; print(json.load(open('$1'))['data']['$2'])" 2>/dev/null; }
bal(){ $M ssafy_fintech_db -N -e "SELECT balance FROM wallet_store_balances WHERE wallet_id=1 AND store_id=1;" 2>/dev/null; }
mkintent(){ local p=$1
  call ${p}_qr POST $Q/api/qr CUSTOMER "" '{"walletId": 1, "bindStoreId": 1}'; local t=$(j ${p}_qr.json tokenId)
  call ${p}_scan POST "$Q/api/qr/$t/scan" OWNER; local s=$(j ${p}_scan.json sessionToken)
  call ${p}_init POST "$Q/cpqr/$s/initiate" OWNER "$(uuid)" '{"storeId": 1, "orderItems": [{"menuId": 1, "quantity": 1}]}'
  j ${p}_init.json intentId > ${p}_intent.txt; }

case "$1" in
main)
echo "===== T1"; echo "[T1-PRE] balance=$(bal)"; bal > t1_pre.txt
mkintent T1; I=$(cat T1_intent.txt); K2=$(uuid); echo "$I $K2" > t1_vars.txt
call T1_approve POST "$Q/payments/$I/approve" CUSTOMER "$K2" '{"pin": "123456"}'
echo "[T1-POST] balance=$(bal)"
echo "===== T2"; call T2_replay POST "$Q/payments/$I/approve" CUSTOMER "$K2" '{"pin": "123456"}'; echo "[T2-POST] balance=$(bal)"
echo "===== T3"; call T3_conflict POST "$Q/payments/$I/approve" CUSTOMER "$K2" '{"pin": "654321"}'; echo "[T3-POST] balance=$(bal)"
echo "===== T4"; echo "[T4-1] balance=$(bal) (pre=$(cat t1_pre.txt))"
$M ssafy_fintech_db -e "SELECT lot_id,lot_status,amount_total,amount_remaining,acquired_at FROM wallet_store_lot WHERE wallet_id=1 AND store_id=1 ORDER BY acquired_at ASC LIMIT 5; SELECT * FROM wallet_lot_moves ORDER BY move_id DESC LIMIT 5;" 2>/dev/null
;;
t5)
echo "===== T5"; mkintent T5; I=$(cat T5_intent.txt); echo "[T5] intent=$I"; echo "[T5-PRE] balance=$(bal)"
KA=$(uuid); KB=$(uuid)
call T5_a POST "$Q/payments/$I/approve" CUSTOMER "$KA" '{"pin": "123456"}' > T5_a.out &
call T5_b POST "$Q/payments/$I/approve" CUSTOMER "$KB" '{"pin": "123456"}' > T5_b.out &
wait; cat T5_a.out T5_b.out; echo "[T5-POST] balance=$(bal)"
$M ssafy_fintech_db -e "SELECT * FROM wallet_lot_moves ORDER BY move_id DESC LIMIT 3;" 2>/dev/null
;;
t7)
echo "===== T7"; $M payment_service -e "SELECT intent_id, HEX(public_id), status, retry_count, recovery_note FROM payment_intent WHERE status='UNCERTAIN';" 2>/dev/null
echo "[T7-2]"; docker logs keeping-qr-service 2>&1 | grep -i 'recovery\|UNCERTAIN' | tail -10
echo "[T7-3]"; docker logs keeping-qr-service 2>&1 | grep -i 'circuit\|CircuitBreaker' | tail -10
echo "[T7-4]"; docker logs keeping-qr-service 2>&1 | grep -i 'resilience\|strict\|walletClient' | tail -10
echo "[T7-5]"; docker logs keeping-qr-service 2>&1 | grep -i 'RestTemplate' | head -10
echo "[T7-act] circuitbreakers endpoint:"; curl -s localhost:8081/actuator/circuitbreakers; echo; curl -s -o /dev/null -w "health %{http_code}\n" localhost:8081/actuator/health
;;
esac
