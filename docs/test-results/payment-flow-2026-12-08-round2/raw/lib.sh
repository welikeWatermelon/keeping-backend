cd /tmp/pft2
M="docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU"
Q=http://localhost:8081
H=(-H "Content-Type: application/json")
uuid(){ python3 -c "import uuid; print(uuid.uuid4())"; }
call(){ local n=$1 m=$2 u=$3 r=$4 k=$5 b=$6 mt=${7:-30}; local a=("${H[@]}" -H "X-Test-User-Id: 1" -H "X-Test-User-Role: $r")
  [ -n "$k" ] && a+=(-H "Idempotency-Key: $k"); [ -n "$b" ] && a+=(-d "$b")
  curl -s --max-time $mt -o $n.json -w "%{http_code}" -X $m "${a[@]}" "$u" > $n.code; echo "[$n] HTTP $(cat $n.code) $(date +%T)"; python3 -m json.tool $n.json 2>/dev/null || cat $n.json; echo; }
j(){ python3 -c "import sys,json; print(json.load(open('$1'))['data']['$2'])" 2>/dev/null; }
SQL(){ docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU "$@" 2>/dev/null; }
bal(){ SQL ssafy_fintech_db -N -e "SELECT balance FROM wallet_store_balances WHERE wallet_id=1 AND store_id=1;"; }
mkintent(){ local p=$1
  call ${p}_qr POST $Q/api/qr CUSTOMER "" '{"walletId": 1, "bindStoreId": 1}' >/dev/null; local t=$(j ${p}_qr.json tokenId)
  call ${p}_scan POST "$Q/api/qr/$t/scan" OWNER >/dev/null; local s=$(j ${p}_scan.json sessionToken)
  call ${p}_init POST "$Q/cpqr/$s/initiate" OWNER "$(uuid)" '{"storeId": 1, "orderItems": [{"menuId": 1, "quantity": 1}]}' >/dev/null
  echo "[$p] qr=$(cat ${p}_qr.code) scan=$(cat ${p}_scan.code) init=$(cat ${p}_init.code)"
  j ${p}_init.json intentId > ${p}_intent.txt; }
LOTQ="SELECT lot_id, amount_total, amount_remaining, acquired_at, lot_status FROM wallet_store_lot WHERE wallet_id=1 AND store_id=1 ORDER BY acquired_at ASC, lot_id ASC;"
