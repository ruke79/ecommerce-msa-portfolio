output "server_instance_id" {
  description = "k3s サーバーのインスタンス — SSM で接続する(SSH なし)"
  value       = aws_instance.server.id
}

output "server_private_ip" {
  description = "k3s サーバーのプライベート IP(エージェントがつながるアドレス)"
  value       = local.server_ip
}

output "agent_instance_ids" {
  description = "エージェントノード(役割 → インスタンス id)"
  value       = { for k, i in aws_instance.agent : k => i.id }
}

output "token_parameter" {
  description = "今回の参加トークンの SSM パラメータ名(値ではない) — destroy の前に消す(verify.sh down が消す)"
  value       = local.token_parameter
}

output "next_steps" {
  description = "apply の後にすること — docs/143 §3"
  value       = <<-EOT
    1) サーバーの初期化ログ(トークンは出ない):
       aws ssm start-session --region ${var.region} --target ${aws_instance.server.id}
       sudo tail -n 30 /var/log/k3s-node-init.log
    2) ノードがすべて Ready · ラベル · テイント(サーバーの中で):
       sudo k3s kubectl get nodes -L ecommerce.io/role
    3) kubeconfig は SSM ポートフォワーディングだけで(6443 は外に開いていない) — docs/143 §3-2
    4) この後は本番 OCI と同じ: シークレット(ops/62) → インフラのオーバーレイ → ops/28 デプロイ — docs/143 §3-4
    5) destroy の後は参加トークンのパラメータ ${local.token_parameter} を手で消す(Terraform の管理外)
  EOT
}
