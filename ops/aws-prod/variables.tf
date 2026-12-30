variable "region" {
  description = "リージョン — 客の大半が韓国 · 日本なのでソウル"
  type        = string
  default     = "ap-northeast-2"
}

variable "name" {
  description = "リソース名の接頭辞 — ノード名(k3s のノード名 = EC2 の Name タグ)もこれで始まる"
  type        = string
  default     = "ecommerce-prod"
  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{2,30}$", var.name))
    error_message = "name は小文字 · 数字 · '-' の 3 ~ 31 文字(k3s のノード名 · SSM のパスに使う)。"
  }
}

variable "vpc_cidr" {
  description = "VPC の帯域 — 他の AWS 検証用 Terraform(10.20 · 10.30)と重ならないように。k3s の Pod(10.42) · サービス(10.43)の帯域とも重なってはいけない"
  type        = string
  default     = "10.40.0.0/16"
  validation {
    condition     = can(cidrnetmask(var.vpc_cidr)) && !startswith(var.vpc_cidr, "10.42.") && !startswith(var.vpc_cidr, "10.43.")
    error_message = "vpc_cidr は CIDR で、k3s の既定帯域(10.42.0.0/16 · 10.43.0.0/16)ではないこと。"
  }
}

variable "k3s_version" {
  description = "k3s のバージョン — 本番 OCI と同じに(エージェントはサーバーより新しいバージョンではいけない)"
  type        = string
  default     = "v1.30.4+k3s1"
  validation {
    condition     = can(regex("^v[0-9]+\\.[0-9]+\\.[0-9]+\\+k3s[0-9]+$", var.k3s_version))
    error_message = "k3s_version は正確なバージョン(例: v1.30.4+k3s1)。"
  }
}

# ノード — 本番の役割(ops/45)と 1 つずつ合わせる。サイズは本番 OCI と比べた最初の値(docs/143 §1) — apply の前に価格 · リクエスト合計を見る。
variable "nodes" {
  description = <<-EOT
    役割ごとのインスタンス · データ EBS(GiB、0 = ルートだけ)。役割は ops/45 と同じ:
      server — k3s サーバー + アプリ · Kafka · Redis 主 · 観測(本番の OCI Ampere 4 OCPU · 24GB)
      db     — PostgreSQL 主 DB だけ(テイント ecommerce.io/db、docs/114)
      data   — PostgreSQL スタンバイ · ES(テイント ecommerce.io/data、docs/112 · 114)
      state  — Redis レプリカ · Sentinel 1 つ · キャッシュシャード · Kafka ブローカー 1 つ(テイント ecommerce.io/state、docs/121)
  EOT
  type = map(object({
    instance_type = string
    data_gb       = number
  }))
  default = {
    server = { instance_type = "r7g.xlarge", data_gb = 100 } # 4 vCPU · 32 GiB — Kafka · Redis · 観測 · デプロイ前バックアップ
    db     = { instance_type = "r7g.large", data_gb = 150 }  # 2 vCPU · 16 GiB — 主 DB と WAL アーカイブ
    data   = { instance_type = "r7g.large", data_gb = 150 }  # スタンバイ + ES(商品 200 万件の索引)
    state  = { instance_type = "m7g.large", data_gb = 50 }   # 2 vCPU · 8 GiB — Redis · Kafka ブローカー
  }
  validation {
    condition     = toset(keys(var.nodes)) == toset(["server", "db", "data", "state"])
    error_message = "nodes は server · db · data · state の 4 つをすべて決める(オーバーレイがそのラベル · テイントを選ぶ)。アプリノードは app_nodes で。"
  }
  validation {
    condition     = alltrue([for n in values(var.nodes) : can(regex("^[a-z][0-9]+g[a-z]*\\.", n.instance_type))])
    error_message = "Graviton(arm64 — 名前に g が付く系列)だけ — 本番 OCI(arm64)と同じイメージ · 同じ測定基準を使う(イメージは 2 アーキテクチャ)。"
  }
  validation {
    condition     = alltrue([for k, n in var.nodes : k == "server" || n.data_gb >= 20])
    error_message = "db · data · state はデータ EBS(data_gb ≥ 20)が必要 — ルートボリュームにデータを置くと、インスタンスを作り直すとき一緒に消える。"
  }
}

variable "app_nodes" {
  description = <<-EOT
    アプリノードの数(役割 app、テイントなし — docs/107)。0 なら本番 OCI のようにアプリがサーバーノードに住む。HPA を常時オンにするときだけ増やす。
    増減するときは先に ops/68 down(ドレイン) — terraform が先に消すと Pod が行き先なく切れる。
  EOT
  type        = number
  default     = 0
  validation {
    condition     = var.app_nodes >= 0 && var.app_nodes <= 4
    error_message = "app_nodes は 0 ~ 4。"
  }
}

variable "app_instance_type" {
  description = "アプリノードのインスタンス — HPA 実験(docs/107)のアプリノードと同じ 4 vCPU 級"
  type        = string
  default     = "c7g.xlarge"
  validation {
    condition     = can(regex("^[a-z][0-9]+g[a-z]*\\.", var.app_instance_type))
    error_message = "Graviton だけ。"
  }
}

variable "root_volume_gb" {
  description = "ルート EBS(gp3) — OS · コンテナイメージ(containerd)。データはデータ EBS に"
  type        = number
  default     = 40
}

variable "snapshot_retain_days" {
  description = "データ EBS のスナップショット(毎日 04:00 UTC — postgres-backup 03:00 の後)を何日残すか — ノード外のコピー(本番 OCI のバックアップのノード外保管の役割)"
  type        = number
  default     = 7
  validation {
    condition     = var.snapshot_retain_days >= 3 && var.snapshot_retain_days <= 35
    error_message = "snapshot_retain_days は 3 ~ 35。"
  }
}

# ── 検証モード(docs/143 §6) — 常時起動せず、月に決めた時間だけ立てて destroy する使い方 ─────────────
variable "final_snapshot" {
  description = "データ EBS を消すとき(destroy)最終スナップショットを残すか — 本番 true、検証 false(スナップショット料金なしできれいに消す)"
  type        = bool
  default     = true
}

variable "daily_snapshots" {
  description = "DLM の毎日のスナップショット(snapshots.tf) — 本番 true、検証 false(数時間だけ立てたデータにノード外のコピーは要らない)"
  type        = bool
  default     = true
}

variable "max_runtime_hours" {
  description = <<-EOT
    0 ならオフ。0 より大きければ各ノードが起動からこの時間たつと自分で電源を切る(stop — コンピューティング料金が止まる)。
    destroy を忘れたときの安全網 — ディスク · パブリック IP 以外の大半の料金(インスタンス)が止まる。延ばすならノードの中で
    'sudo systemctl stop k3s-max-runtime.timer'.
  EOT
  type        = number
  default     = 0
  validation {
    condition     = var.max_runtime_hours >= 0 && var.max_runtime_hours <= 72
    error_message = "max_runtime_hours は 0(オフ) ~ 72。"
  }
}

# ── 低価格の実験(docs/143 §7)— ノード 4 台の形はそのまま、バースト型 t4g · Spot で QoS を下げる。常時運用の用途ではない ──────────
variable "spot_roles" {
  description = <<-EOT
    Spot で立てる役割(server · db · data · state · app)。空ならすべてオンデマンド(既定)。
    永続リクエスト + 回収時は「停止」(stop)— ルート · データ EBS と私設 IP が残り、空きが出れば同じインスタンスが再び起動する。
    回収 = そのノードの障害(F-16 の A1 ~ A3 と同じ形)— わざと受けてみる実験にだけ使う。
  EOT
  type        = list(string)
  default     = []
  validation {
    condition     = alltrue([for r in var.spot_roles : contains(["server", "db", "data", "state", "app"], r)])
    error_message = "spot_roles は server · db · data · state · app の中からだけ。"
  }
}

variable "burstable_credits" {
  description = <<-EOT
    t 系(t4g)の CPU クレジット — standard(既定): クレジットが尽きるとベースライン性能に縛られる(料金は増えない — 下げた QoS)。
    unlimited はベースラインを超えた分を別に払う(vCPU 時間あたりの料金)— 低価格の実験の上限を崩すので選ばない。
  EOT
  type        = string
  default     = "standard"
  validation {
    condition     = contains(["standard", "unlimited"], var.burstable_credits)
    error_message = "burstable_credits は standard か unlimited。"
  }
}

variable "budget_monthly_usd" {
  description = "AWS Budgets の月の上限(USD) — 0 なら作らない。実績 80% · 予測 100% で budget_email に知らせる(アカウント全体の費用が基準)"
  type        = number
  default     = 0
}

variable "budget_email" {
  description = "予算アラートの受信アドレス — terraform.tfvars · verify.tfvars だけに書く(コミットしない)。空なら予算を作らない"
  type        = string
  default     = ""
}
