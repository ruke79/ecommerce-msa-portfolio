# セキュリティグループ 1 つ — ノード同士はすべて開け、外から入るルールは **1 つもない**:
#   · 管理は SSM Session Manager(下の IAM) — SSH(22)を開けず、鍵もない。
#   · 客は Cloudflare Tunnel(cloudflared が中から外へ接続) — 本番 OCI と同じくインバウンドの Web ポート 0(B-85)。
#   · k3s API(6443) · kubelet(10250) · flannel(8472/udp) · 観測ポートは同じセキュリティグループの中からだけ届く(観測ポートの公開禁止)。
#   · Pod 間の制御は NetworkPolicy(k8s/95 · k8s/97)の役目 — セキュリティグループはノードの境界だけ。
resource "aws_security_group" "cluster" {
  name        = "${var.name}-cluster"
  description = "k3s nodes - all traffic between members only, no inbound from outside"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name}-cluster" }
}

resource "aws_vpc_security_group_ingress_rule" "cluster_self" {
  security_group_id            = aws_security_group.cluster.id
  referenced_security_group_id = aws_security_group.cluster.id
  ip_protocol                  = "-1"
  description                  = "k3s nodes to each other (6443, 10250, 8472/udp, pods)"
}

# 出る道は開ける — イメージ(GHCR) · パッケージ · Cloudflare トンネル · 決済 · メール · Atlas。Pod ごとの出る道は k8s/97 が絞る。
resource "aws_vpc_security_group_egress_rule" "cluster_out" {
  security_group_id = aws_security_group.cluster.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "-1"
  description       = "outbound (images, tunnel, payment, mail) - narrowed per pod by k8s/97"
}

# ── ノード IAM — SSM 管理 + k3s 参加トークンのパラメータ 1 つ ──────────────────────────────
# 参加トークンは Terraform が作らない(作ると状態ファイルに平文で残る)。サーバーが初回起動に自分のトークンを SecureString で書き
# (PutParameter — その名前 1 つだけ)、エージェントは読むだけ(GetParameter)。パラメータは Terraform の管理外 — destroy の後に手で消す(docs/143 §5)。
# 名前に **今回のサーバーのインスタンス id** を入れる — 立てて消すを繰り返すと(検証モード)固定の名前は前の回のサーバーのトークンを持っていて、
# 新しいエージェントが新しいサーバーより先にその古いトークンを読み、間違ったトークンでずっと参加できない。
data "aws_caller_identity" "me" {}

locals {
  token_prefix        = "/${var.name}/k3s"
  token_parameter     = "${local.token_prefix}/${aws_instance.server.id}/token"
  token_parameter_arn = "arn:aws:ssm:${var.region}:${data.aws_caller_identity.me.account_id}:parameter${local.token_parameter}"
}

resource "aws_iam_role" "node" {
  for_each = toset(["server", "agent"])
  name     = "${var.name}-${each.key}"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "ec2.amazonaws.com" }
      Action    = "sts:AssumeRole"
    }]
  })
}

resource "aws_iam_role_policy_attachment" "node_ssm" {
  for_each   = aws_iam_role.node
  role       = each.value.name
  policy_arn = "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore"
}

resource "aws_iam_role_policy" "server_token_write" {
  name = "k3s-token-write"
  role = aws_iam_role.node["server"].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect   = "Allow"
      Action   = ["ssm:PutParameter", "ssm:GetParameter"]
      Resource = local.token_parameter_arn
    }]
  })
}

resource "aws_iam_role_policy" "agent_token_read" {
  name = "k3s-token-read"
  role = aws_iam_role.node["agent"].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect   = "Allow"
      Action   = ["ssm:GetParameter"]
      Resource = local.token_parameter_arn
    }]
  })
}

resource "aws_iam_instance_profile" "node" {
  for_each = aws_iam_role.node
  name     = "${var.name}-${each.key}"
  role     = each.value.name
}
