#!/bin/bash
source <(sed -n '2,20p' /tmp/pft/run.sh)
cd /tmp/pft
echo "===== T6"; mkintent T6; I=$(cat T6_intent.txt); echo "[T6] intent=$I created=$(date '+%F %T')"
sleep 190
echo "[T6] approve at $(date '+%F %T')"
call T6_approve POST "$Q/payments/$I/approve" CUSTOMER "$(uuid)" '{"pin": "123456"}'
$M payment_service -e "SELECT intent_id, status, expires_at, updated_at FROM payment_intent WHERE intent_id=(SELECT max(intent_id) FROM payment_intent);" 2>/dev/null
echo "[T6] balance=$(bal)"
echo T6_DONE
