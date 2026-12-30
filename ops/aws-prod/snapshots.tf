# データ EBS の毎日のスナップショット — ノード外のコピー(本番 OCI でバックアップのノード外保管がしていた役割)。04:00 UTC — postgres-backup(03:00) が終わった後。
# スナップショットはクラッシュ一貫(crash-consistent): PostgreSQL は WAL で戻るが、復旧の第一は今まで通り pg_basebackup · WAL アーカイブ(ops/29)
# で、これは「ノード · ボリュームを丸ごと失ったとき」の最後のコピー(docs/143 §3-3)。
resource "aws_iam_role" "dlm" {
  count = var.daily_snapshots ? 1 : 0
  name  = "${var.name}-dlm"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "dlm.amazonaws.com" }
      Action    = "sts:AssumeRole"
    }]
  })
}

resource "aws_iam_role_policy_attachment" "dlm" {
  count      = var.daily_snapshots ? 1 : 0
  role       = aws_iam_role.dlm[0].name
  policy_arn = "arn:aws:iam::aws:policy/service-role/AWSDataLifecycleManagerServiceRole"
}

resource "aws_dlm_lifecycle_policy" "daily" {
  count              = var.daily_snapshots ? 1 : 0
  description        = "${var.name} data volumes daily"
  execution_role_arn = aws_iam_role.dlm[0].arn
  state              = "ENABLED"
  policy_details {
    resource_types = ["VOLUME"]
    target_tags    = { Snapshot = "${var.name}-daily" }
    schedule {
      name = "daily-0400utc"
      create_rule {
        interval      = 24
        interval_unit = "HOURS"
        times         = ["04:00"]
      }
      retain_rule {
        count = var.snapshot_retain_days
      }
      copy_tags = true
    }
  }
}
