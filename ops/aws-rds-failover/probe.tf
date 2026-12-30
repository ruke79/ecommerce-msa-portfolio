# プローブ EC2 — Amazon Linux 2023 arm64(SSM エージェント · aws CLI が入っている)。psql でコミットごとに連番を 1 つ入れる(docs/144 §3)。
# プローブスクリプトはリポジトリの ops/tools/pg-write-probe-host.sh をそのまま載せる(起動スクリプトが /usr/local/bin に置く)。
data "aws_ssm_parameter" "al2023" {
  name = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64"
}

resource "aws_instance" "probe" {
  ami                                  = data.aws_ssm_parameter.al2023.value
  instance_type                        = var.probe_instance_type
  subnet_id                            = aws_subnet.public.id
  vpc_security_group_ids               = [aws_security_group.probe.id]
  iam_instance_profile                 = aws_iam_instance_profile.probe.name
  instance_initiated_shutdown_behavior = "stop"

  metadata_options {
    http_tokens                 = "required" # IMDSv2 のみ
    http_put_response_hop_limit = 1
  }

  root_block_device {
    volume_type = "gp3"
    volume_size = 8
    encrypted   = true
  }

  user_data = templatefile("${path.module}/templates/probe-host.sh.tftpl", {
    max_hours  = var.max_runtime_hours
    region     = var.region
    db_host    = aws_db_instance.this.address
    secret_arn = aws_db_instance.this.master_user_secret[0].secret_arn
    probe_b64  = base64encode(file("${path.module}/../tools/pg-write-probe-host.sh"))
  })

  tags = { Name = "${var.name}-probe" }
}
