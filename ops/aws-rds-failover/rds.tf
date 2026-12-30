# RDS PostgreSQL Multi-AZ(DB インスタンス) — 主は一つの AZ、同期待機は別の AZ(読めない)。フェイルオーバーでエンドポイントの DNS が待機へ変わる。
# 測定中にエンジンが自分で版を上げて再起動しないよう auto_minor_version_upgrade を切る · 変えた設定はすぐに(apply_immediately)。
# 実習なので消しやすく(削除保護なし · 最終スナップショットなし) — データはプローブの表だけ。
resource "aws_db_subnet_group" "this" {
  name       = "${var.name}-db"
  subnet_ids = aws_subnet.private[*].id
}

resource "aws_db_instance" "this" {
  identifier     = "${var.name}-pg"
  engine         = "postgres"
  engine_version = var.db_engine_version
  instance_class = var.db_instance_class

  allocated_storage = 20
  storage_type      = "gp3"
  storage_encrypted = true

  username                    = "postgres"
  manage_master_user_password = true # マスターパスワードは RDS が Secrets Manager に — 状態ファイルに値がない

  db_subnet_group_name   = aws_db_subnet_group.this.name
  vpc_security_group_ids = [aws_security_group.rds.id]
  publicly_accessible    = false
  multi_az               = true

  auto_minor_version_upgrade = false
  apply_immediately          = true
  backup_retention_period    = 1
  deletion_protection        = false
  skip_final_snapshot        = true
}
