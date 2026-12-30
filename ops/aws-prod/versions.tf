# AWS 本番 — 今の本番(OCI k3s ノード 4 台 + アプリノード)を同じ形で AWS EC2 に移す。順序 · 理由は docs/143。
# k3s · マニフェスト · ops/28 デプロイ · オーバーレイ(postgres-db-node · redis-sentinel · kafka-ha · tunnel-spread · es-data-node)はそのまま使い、
# このディレクトリはその下の機械だけを作る: VPC · ノード(サーバー · db · data · state · アプリ) · データ EBS · EBS スナップショット(ノード外のコピー)。
# 状態ファイル(terraform.tfstate)はローカルだけ — コミットしない(.gitignore)。秘密の値は Terraform に入れない:
# k3s の参加トークンはサーバーが初回起動に SSM パラメータへ直接書き、エージェントが読む(状態ファイルに残らない — docs/143 §2-3)。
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
