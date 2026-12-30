# 月の予算アラート — 検証モード(docs/143 §6)で「付けたまま忘れる」をお金が出る前に知らせる。予算 2 つまでは無料。
# アカウント全体の費用が基準(タグで絞るにはコスト配分タグを先に有効にする必要があるため — このアカウントをこの用途だけに使う前提)。
# 受信アドレスは tfvars だけに(コミットしない) — 空なら作らない。
resource "aws_budgets_budget" "monthly" {
  count        = var.budget_monthly_usd > 0 && var.budget_email != "" ? 1 : 0
  name         = "${var.name}-monthly"
  budget_type  = "COST"
  limit_amount = tostring(var.budget_monthly_usd)
  limit_unit   = "USD"
  time_unit    = "MONTHLY"

  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 80
    threshold_type             = "PERCENTAGE"
    notification_type          = "ACTUAL"
    subscriber_email_addresses = [var.budget_email]
  }

  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 100
    threshold_type             = "PERCENTAGE"
    notification_type          = "FORECASTED"
    subscriber_email_addresses = [var.budget_email]
  }
}
