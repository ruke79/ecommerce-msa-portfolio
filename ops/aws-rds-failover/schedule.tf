# 忘れたときの安全網 — 作成から max_runtime_hours が過ぎたら RDS を止める(EventBridge Scheduler が RDS API を直接呼ぶ — Lambda なし)。
# 止めた RDS はストレージ料金だけが残り、7 日後に AWS が自分で起動し直す — だから終わったら必ず run.sh down。
# 時刻は最初の作成で一度だけ決める(ignore_changes — apply し直しても延ばさない)。
resource "aws_iam_role" "scheduler" {
  name = "${var.name}-scheduler"
  assume_role_policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Principal = { Service = "scheduler.amazonaws.com" }, Action = "sts:AssumeRole" }]
  })
}

resource "aws_iam_role_policy" "scheduler_stop_db" {
  name = "stop-db"
  role = aws_iam_role.scheduler.id
  policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Action = ["rds:StopDBInstance"], Resource = aws_db_instance.this.arn }]
  })
}

resource "aws_scheduler_schedule" "stop_db" {
  name                         = "${var.name}-stop-db"
  schedule_expression          = "at(${formatdate("YYYY-MM-DD'T'hh:mm:ss", timeadd(plantimestamp(), "${var.max_runtime_hours}h"))})"
  schedule_expression_timezone = "UTC"
  flexible_time_window {
    mode = "OFF"
  }
  target {
    arn      = "arn:aws:scheduler:::aws-sdk:rds:stopDBInstance"
    role_arn = aws_iam_role.scheduler.arn
    input    = jsonencode({ DbInstanceIdentifier = aws_db_instance.this.identifier })
  }
  lifecycle {
    ignore_changes = [schedule_expression]
  }
}

# 月の予算アラート(任意) — 実績 80% · 予測 100%。アカウント全体の費用が基準。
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
