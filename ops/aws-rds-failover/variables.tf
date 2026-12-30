variable "region" {
  description = "リージョン — aws-prod と同じソウル"
  type        = string
  default     = "ap-northeast-2"
}

variable "name" {
  description = "リソース名の接頭辞(RDS 識別子 · タグ)"
  type        = string
  default     = "rds-failover"
  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{2,30}$", var.name))
    error_message = "name は小文字 · 数字 · '-' で 3 ~ 31 文字。"
  }
}

variable "vpc_cidr" {
  description = "VPC の帯域 — 他の AWS Terraform(10.20 · 10.30 · 10.40)と k3s の帯域(10.42 · 10.43)を避ける"
  type        = string
  default     = "10.50.0.0/16"
  validation {
    condition     = can(cidrhost(var.vpc_cidr, 0)) && !contains(["10.20.0.0", "10.30.0.0", "10.40.0.0", "10.42.0.0", "10.43.0.0"], cidrhost(var.vpc_cidr, 0))
    error_message = "vpc_cidr は CIDR で、他のスタック · k3s の帯域と重ならないこと。"
  }
}

variable "db_instance_class" {
  description = "RDS インスタンス — 最小の Graviton。切り替え時間は大きさより検知 · DNS で決まるので小さく測る(docs/144 §2)"
  type        = string
  default     = "db.t4g.micro"
  validation {
    condition     = can(regex("^db\\.[a-z][0-9]+g[a-z]*\\.", var.db_instance_class))
    error_message = "Graviton(db.*g.*) だけ — 本番(arm64)と同じ系列。"
  }
}

variable "db_engine_version" {
  description = "PostgreSQL のメジャー版 — 本番の主 DB(postgres:16-alpine)と同じ"
  type        = string
  default     = "16"
}

variable "probe_instance_type" {
  description = "プローブ EC2 — psql を動かすだけ。大きさは導入(dnf)が決める: 550 ~ 650MB が要るので nano は OOM で落ち、micro は余裕がない(docs/144 §4-1)"
  type        = string
  default     = "t4g.small"
  validation {
    condition     = can(regex("^[a-z][0-9]+g[a-z]*\\.", var.probe_instance_type)) && !can(regex("\\.(nano|micro)$", var.probe_instance_type))
    error_message = "Graviton のみ · small 以上(nano · micro は psql の導入中にメモリが足りない)."
  }
}

variable "max_runtime_hours" {
  description = <<-EOT
    忘れたときの安全網 — 作成からこの時間が過ぎたら RDS を止め(EventBridge Scheduler)、プローブ EC2 は起動からこの時間で電源を切る。
    切れない(1 ~ 24) — このスタックは測って消すためだけに使う。止めた RDS は 7 日後に AWS が起動し直す — それでも down。
  EOT
  type        = number
  default     = 8
  validation {
    condition     = var.max_runtime_hours >= 1 && var.max_runtime_hours <= 24
    error_message = "max_runtime_hours は 1 ~ 24。"
  }
}

variable "budget_monthly_usd" {
  description = "AWS Budgets の月の上限(USD) — 0 なら作らない(aws-prod の検証モードに既にあれば 0 に)"
  type        = number
  default     = 0
}

variable "budget_email" {
  description = "予算通知を受けるアドレス — terraform.tfvars にだけ(コミットしない)。空なら予算を作らない"
  type        = string
  default     = ""
}
