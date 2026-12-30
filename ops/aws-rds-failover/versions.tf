# RDS フェイルオーバー比較 — マネージド RDS PostgreSQL Multi-AZ の切り替え時間を、自作の高可用性(docs/125 — 手動昇格 · CloudNativePG)と
# 同じ書き込みプローブ(ops/tools/pg-write-probe.sh の数え方)で測る。手順 · 理由 · 結果の表は docs/144。
# 作るのはその測定に要るものだけ: VPC(AZ 2 つ) · RDS Multi-AZ · プローブ EC2 1 台 · 自動停止 · (任意)予算アラート。
# 状態ファイルはローカルだけ — コミットしない(.gitignore)。RDS のマスターパスワードは RDS が Secrets Manager に作る(状態ファイルに値がない)。
terraform {
  required_version = ">= 1.6"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
  }
}

provider "aws" {
  region = var.region
  default_tags {
    tags = {
      Project = "ecommerce-msa"
      Stack   = var.name
    }
  }
}
