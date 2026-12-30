# ノード — Ubuntu 24.04 arm64(本番 OCI と同じディストリビューション · アーキテクチャ)。プライベート IP を固定し、サーバーのアドレス(https://<サーバーのプライベート IP>:6443)が
# 作り直しても同じ。ノード名 = "<name>-<役割>" — k3s のノード名と EC2 の Name タグが同じ。
# ラベル · テイントは ops/45 と同じ値(オーバーレイ postgres-db-node · redis-sentinel · kafka-ha · es-data-node が選ぶ — テスト AwsProdTerraformTest)。
data "aws_ssm_parameter" "ubuntu_arm64" {
  name = "/aws/service/canonical/ubuntu/server/24.04/stable/current/arm64/hvm/ebs-gp3/ami-id"
}

locals {
  server_ip = cidrhost(local.subnet, 10)

  # 役割 → k3s エージェント設定(ops/45 の --node-label · --node-taint と同じ値)
  agent_roles = {
    db = {
      labels = ["ecommerce.io/role=db", "ecommerce.io/db=true"]
      taints = ["ecommerce.io/db=true:NoSchedule"]
    }
    data = {
      labels = ["ecommerce.io/role=data", "ecommerce.io/data=true"]
      taints = ["ecommerce.io/data=true:NoSchedule"]
    }
    state = {
      labels = ["ecommerce.io/role=state", "ecommerce.io/state=true"]
      taints = ["ecommerce.io/state=true:NoSchedule"]
    }
    app = {
      labels = ["ecommerce.io/role=app"]
      taints = []
    }
  }

  # エージェント一覧 — 固定の役割 3 つ(プライベート IP .11 ~ .13) + アプリノード(.20 ~)
  agents = merge(
    {
      for i, role in ["db", "data", "state"] : role => {
        role          = role
        instance_type = var.nodes[role].instance_type
        data_gb       = var.nodes[role].data_gb
        private_ip    = cidrhost(local.subnet, 11 + i)
      }
    },
    {
      for i in range(var.app_nodes) : "app-${i + 1}" => {
        role          = "app"
        instance_type = var.app_instance_type
        data_gb       = 0
        private_ip    = cidrhost(local.subnet, 20 + i)
      }
    }
  )

  # データ EBS を持つノード(サーバーは data_gb が 0 ならルートだけ)
  data_volumes = merge(
    var.nodes.server.data_gb > 0 ? { server = var.nodes.server.data_gb } : {},
    { for k, a in local.agents : k => a.data_gb if a.data_gb > 0 }
  )
}

# データ EBS — local-path のストレージ(/var/lib/rancher/k3s/storage — PVC が住む場所)をルートと分けておく。
# インスタンスを作り直してもボリュームは残り、毎日のスナップショット(snapshots.tf — daily_snapshots)の対象になる。削除時は最終スナップショット(final_snapshot)。
resource "aws_ebs_volume" "data" {
  for_each          = local.data_volumes
  availability_zone = local.az
  size              = each.value
  type              = "gp3"
  encrypted         = true
  tags = {
    Name     = "${var.name}-${each.key}-data"
    Snapshot = "${var.name}-daily"
  }
  # prevent_destroy は使わない — Terraform はその値を変数で受けられず、検証モード(立てて消す)の destroy まで止める。
  # 代わりに削除時の最終スナップショット(本番の既定 true)。本番で本当に消す前にはデプロイ前バックアップ(ops/72)をノードの外へ(docs/143 §5)。
  final_snapshot = var.final_snapshot
}

resource "aws_instance" "server" {
  ami                    = data.aws_ssm_parameter.ubuntu_arm64.value
  instance_type          = var.nodes.server.instance_type
  subnet_id              = aws_subnet.nodes.id
  private_ip             = local.server_ip
  vpc_security_group_ids = [aws_security_group.cluster.id]
  iam_instance_profile   = aws_iam_instance_profile.node["server"].name
  # 低価格の実験(docs/143 §7)— Spot は永続リクエスト + 回収時は停止(EBS · 私設 IP が残る)、t 系はクレジット方式を書く
  dynamic "instance_market_options" {
    for_each = contains(var.spot_roles, "server") ? [1] : []
    content {
      market_type = "spot"
      spot_options {
        spot_instance_type             = "persistent"
        instance_interruption_behavior = "stop"
      }
    }
  }
  dynamic "credit_specification" {
    for_each = startswith(var.nodes.server.instance_type, "t") ? [1] : []
    content {
      cpu_credits = var.burstable_credits
    }
  }
  root_block_device {
    volume_type = "gp3"
    volume_size = var.root_volume_gb
    encrypted   = true
  }
  metadata_options {
    http_tokens                 = "required" # IMDSv2 のみ
    http_put_response_hop_limit = 1          # Pod からメタデータ(インスタンスロールの認証情報)に届かないように
  }
  user_data = templatefile("${path.module}/templates/k3s-node.sh.tftpl", {
    node_name      = "${var.name}-server"
    k3s_version    = var.k3s_version
    k3s_mode       = "server"
    server_ip      = local.server_ip
    region         = var.region
    token_prefix   = local.token_prefix
    server_id      = "" # サーバーは自分の id を IMDS から読む(自分のリソースをテンプレートから指せない)
    data_volume_id = try(aws_ebs_volume.data["server"].id, "")
    max_hours      = var.max_runtime_hours
    node_labels    = []
    node_taints    = []
  })
  tags = { Name = "${var.name}-server", Role = "server" }
  lifecycle {
    # サーバー = クラスターの etcd(sqlite) · 証明書。新しい AMI · 起動スクリプトの変更で作り直さない — 起動スクリプトは初回起動だけ
    # 動き(cloud-init)、k3s のバージョンアップ · 設定変更はノードの中でする(docs/143 §4)。わざと作り直すときだけ -replace。
    ignore_changes = [ami, user_data]
  }
}

resource "aws_instance" "agent" {
  for_each               = local.agents
  ami                    = data.aws_ssm_parameter.ubuntu_arm64.value
  instance_type          = each.value.instance_type
  subnet_id              = aws_subnet.nodes.id
  private_ip             = each.value.private_ip
  vpc_security_group_ids = [aws_security_group.cluster.id]
  iam_instance_profile   = aws_iam_instance_profile.node["agent"].name
  # 低価格の実験(docs/143 §7)— Spot は永続リクエスト + 回収時は停止(EBS · 私設 IP が残る)、t 系はクレジット方式を書く
  dynamic "instance_market_options" {
    for_each = contains(var.spot_roles, each.value.role) ? [1] : []
    content {
      market_type = "spot"
      spot_options {
        spot_instance_type             = "persistent"
        instance_interruption_behavior = "stop"
      }
    }
  }
  dynamic "credit_specification" {
    for_each = startswith(each.value.instance_type, "t") ? [1] : []
    content {
      cpu_credits = var.burstable_credits
    }
  }
  root_block_device {
    volume_type = "gp3"
    volume_size = var.root_volume_gb
    encrypted   = true
  }
  metadata_options {
    http_tokens                 = "required"
    http_put_response_hop_limit = 1
  }
  user_data = templatefile("${path.module}/templates/k3s-node.sh.tftpl", {
    node_name      = "${var.name}-${each.key}"
    k3s_version    = var.k3s_version
    k3s_mode       = "agent"
    server_ip      = local.server_ip
    region         = var.region
    token_prefix   = local.token_prefix
    server_id      = aws_instance.server.id
    data_volume_id = try(aws_ebs_volume.data[each.key].id, "")
    max_hours      = var.max_runtime_hours
    node_labels    = local.agent_roles[each.value.role].labels
    node_taints    = local.agent_roles[each.value.role].taints
  })
  tags = { Name = "${var.name}-${each.key}", Role = each.value.role }
  lifecycle {
    # 状態ノード(db · data · state)を作り直すとその上の Pod の移り先がない — サーバーと同じ理由で止める。
    ignore_changes = [ami, user_data]
  }
  depends_on = [aws_instance.server]
}

resource "aws_volume_attachment" "data" {
  for_each    = local.data_volumes
  device_name = "/dev/sdf" # Nitro では nvme デバイスに見える — 起動スクリプトはボリューム id(シリアル)で探す
  volume_id   = aws_ebs_volume.data[each.key].id
  instance_id = each.key == "server" ? aws_instance.server.id : aws_instance.agent[each.key].id
}
