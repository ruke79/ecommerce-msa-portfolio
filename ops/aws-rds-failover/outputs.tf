output "rds_identifier" {
  description = "RDS 識別子 — run.sh が failover · events · status に使う"
  value       = aws_db_instance.this.identifier
}

output "rds_endpoint" {
  description = "RDS エンドポイント(DNS 名 — フェイルオーバーで指す先が変わる)"
  value       = aws_db_instance.this.address
}

output "probe_instance_id" {
  description = "プローブ EC2 — run.sh probe が SSM でコマンドを送る"
  value       = aws_instance.probe.id
}

output "master_secret_arn" {
  description = "RDS マスターシークレットの ARN(値ではない)"
  value       = aws_db_instance.this.master_user_secret[0].secret_arn
}

output "next_steps" {
  description = "apply の後にすること — docs/144 §3"
  value       = <<-EOT
    1) ./ops/aws-rds-failover/run.sh status        # available · Multi-AZ True · 主 AZ / 待機 AZ
    2) ./ops/aws-rds-failover/run.sh probe start t1 # 60 秒ほど書かせる
    3) ./ops/aws-rds-failover/run.sh failover       # T0 — 主を再起動しながら待機へ引き渡す
    4) status が available に戻ってから 2 分 → probe stop t1 → probe report t1 → events
    5) 終わったら ./ops/aws-rds-failover/run.sh down(停止予約: ${var.max_runtime_hours} 時間後)
  EOT
}
