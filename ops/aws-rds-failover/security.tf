# セキュリティグループ 2 つ — 外からの受信ルールは一つもない。RDS はプローブの SG から 5432 だけを受ける。
# 管理は SSM Session Manager — SSH なし · 鍵なし。
resource "aws_security_group" "probe" {
  name        = "${var.name}-probe"
  description = "write probe - no inbound"
  vpc_id      = aws_vpc.this.id
}

resource "aws_vpc_security_group_egress_rule" "probe_out" {
  security_group_id = aws_security_group.probe.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "-1"
}

resource "aws_security_group" "rds" {
  name        = "${var.name}-rds"
  description = "postgres from the probe only"
  vpc_id      = aws_vpc.this.id
}

resource "aws_vpc_security_group_ingress_rule" "rds_from_probe" {
  security_group_id            = aws_security_group.rds.id
  referenced_security_group_id = aws_security_group.probe.id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}

# ── プローブの IAM — SSM 管理 + RDS マスターシークレット 1 つの読み取り ──────────────────────────────
# シークレットの値はプローブが書く直前に読み、環境変数だけで渡す(画面 · ファイル · 状態ファイルにない)。
resource "aws_iam_role" "probe" {
  name = "${var.name}-probe"
  assume_role_policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Principal = { Service = "ec2.amazonaws.com" }, Action = "sts:AssumeRole" }]
  })
}

resource "aws_iam_role_policy_attachment" "probe_ssm" {
  role       = aws_iam_role.probe.name
  policy_arn = "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore"
}

resource "aws_iam_role_policy" "probe_secret_read" {
  name = "rds-master-secret-read"
  role = aws_iam_role.probe.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect   = "Allow"
      Action   = ["secretsmanager:GetSecretValue"]
      Resource = aws_db_instance.this.master_user_secret[0].secret_arn
    }]
  })
}

resource "aws_iam_instance_profile" "probe" {
  name = "${var.name}-probe"
  role = aws_iam_role.probe.name
}
