#!/usr/bin/env bash
# RDS フェイルオーバー比較を作業 PC から回す(docs/144 §3) — terraform · aws CLI が要る(プロファイルは AWS_PROFILE)。
#
#   ./ops/aws-rds-failover/run.sh up                      # apply(確認は terraform が聞く — RDS Multi-AZ は 15 ~ 25 分)
#   ./ops/aws-rds-failover/run.sh status                  # 状態 · Multi-AZ · 主 AZ · 待機 AZ(切り替え後に二つが入れ替わる)
#   ./ops/aws-rds-failover/run.sh probe start|stop|report <名前>   # プローブ EC2 で pg-write-probe-host を SSM で
#   ./ops/aws-rds-failover/run.sh failover                # 主を再起動しながら待機へ引き渡す(T0 を記録する)
#   ./ops/aws-rds-failover/run.sh events [分]             # RDS イベント(既定 60 分) — AWS が記した切り替えの開始 · 終了
#   ./ops/aws-rds-failover/run.sh down                    # destroy
#
# 環境: TERRAFORM(terraform) · AWS_CLI(aws)
set -euo pipefail
cd "$(dirname "$0")"

TF="${TERRAFORM:-terraform}"
AWS="${AWS_CLI:-aws}"
die() { echo "rds-failover: ✗ $*" >&2; exit 1; }
out() { "$TF" output -raw "$1" 2>/dev/null || die "terraform output $1 がない — 先に up"; }
# 変数ファイルがなければ既定のリージョン — sed が失敗しても pipefail · set -e で黙って終わらないように
region() { [ -f terraform.tfvars ] && awk -F'"' '/^region *=/{print $2; exit}' terraform.tfvars || true; }
R="$(region)"; R="${R:-ap-northeast-2}"

ACTION="${1:-}"
case "$ACTION" in
up)
    [ -f terraform.tfvars ] || die "terraform.tfvars がない — cp terraform.tfvars.example terraform.tfvars"
    [ -d .terraform ] || "$TF" init -input=false >/dev/null
    "$TF" apply
    ;;
down)
    "$TF" destroy
    ;;
status)
    "$AWS" rds describe-db-instances --region "$R" --db-instance-identifier "$(out rds_identifier)" \
        --query 'DBInstances[0].[DBInstanceStatus,MultiAZ,AvailabilityZone,SecondaryAvailabilityZone]' --output text
    ;;
probe)
    sub="${2:-}"; name="${3:-}"
    case "$sub" in start|stop|report) ;; *) die "使い方: $0 probe start|stop|report <名前>" ;; esac
    # 名前はプローブ EC2 のシェルコマンドに入る — AWS に送る前に絞る
    [[ "$name" =~ ^[a-z0-9]([a-z0-9-]{0,30}[a-z0-9])?$ ]] || die "名前は小文字 · 数字 · - で 32 文字まで: $name"
    id="$(out probe_instance_id)"
    cid="$("$AWS" ssm send-command --region "$R" --instance-ids "$id" --document-name AWS-RunShellScript \
        --parameters "{\"commands\":[\"/usr/local/bin/pg-write-probe-host $sub $name\"]}" \
        --query Command.CommandId --output text)"
    st=""
    for _ in $(seq 1 60); do
        sleep 2
        st="$("$AWS" ssm get-command-invocation --region "$R" --command-id "$cid" --instance-id "$id" --query Status --output text 2>/dev/null || true)"
        case "$st" in Pending|InProgress|Delayed|"") continue ;; *) break ;; esac
    done
    "$AWS" ssm get-command-invocation --region "$R" --command-id "$cid" --instance-id "$id" \
        --query '[StandardOutputContent,StandardErrorContent]' --output text
    [ "$st" = Success ] || die "プローブのコマンドが $st で終わった"
    ;;
failover)
    db="$(out rds_identifier)"
    read -r status multi < <("$AWS" rds describe-db-instances --region "$R" --db-instance-identifier "$db" \
        --query 'DBInstances[0].[DBInstanceStatus,MultiAZ]' --output text)
    [ "$multi" = True ] || die "Multi-AZ ではない($multi) — 切り替える待機がない"
    [ "$status" = available ] || die "いまの状態が $status — available のときだけ"
    t0="$(date -u +%s)"
    "$AWS" rds reboot-db-instance --region "$R" --db-instance-identifier "$db" --force-failover >/dev/null
    echo "rds-failover: T0=$t0 ($(date -u -d "@$t0" +%FT%TZ 2>/dev/null || echo epoch)) — 主を再起動しながら待機へ引き渡す"
    ;;
events)
    min="${2:-60}"
    [[ "$min" =~ ^[0-9]+$ ]] || die "分は数字: $min"
    "$AWS" rds describe-events --region "$R" --source-type db-instance --source-identifier "$(out rds_identifier)" \
        --duration "$min" --query 'Events[].[Date,Message]' --output text
    ;;
*)
    die "使い方: $0 up|status|probe|failover|events|down"
    ;;
esac
