# パブリックサブネット 1 つ(単一 AZ — 本番 OCI も 1 か所。複数 AZ はノード間の料金 · 遅延が付き、主 DB の昇格が手作業なので得るものが少ない — docs/143 §1-2)。
# NAT ゲートウェイは作らない: ノードはパブリック IP で外へ出るだけで、入る道はない(セキュリティグループ — security.tf)。
# 客は Cloudflare Tunnel(cloudflared が中から外へ接続)だけ — 本番 OCI と同じくインバウンドの Web ポート 0(B-85)。
data "aws_availability_zones" "available" {
  state = "available"
}

locals {
  az     = data.aws_availability_zones.available.names[0]
  subnet = cidrsubnet(var.vpc_cidr, 8, 1)
}

resource "aws_vpc" "this" {
  cidr_block           = var.vpc_cidr
  enable_dns_hostnames = true
  enable_dns_support   = true
  tags                 = { Name = var.name }
}

resource "aws_internet_gateway" "this" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = var.name }
}

resource "aws_subnet" "nodes" {
  vpc_id            = aws_vpc.this.id
  cidr_block        = local.subnet
  availability_zone = local.az
  # 外へ出るためだけのパブリック IP(停止 · 起動で変わってよい — クラスターはプライベート IP だけで互いにつながる)
  map_public_ip_on_launch = true
  tags                    = { Name = "${var.name}-nodes" }
}

resource "aws_route_table" "nodes" {
  vpc_id = aws_vpc.this.id
  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.this.id
  }
  tags = { Name = "${var.name}-nodes" }
}

resource "aws_route_table_association" "nodes" {
  subnet_id      = aws_subnet.nodes.id
  route_table_id = aws_route_table.nodes.id
}
