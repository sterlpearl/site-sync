# A safety net for the test sessions (issue #10's $10 cap). It covers the whole account's monthly
# spend on resources, not only these ones, but leaves out support plan fees. AWS updates budget
# data a few times a day, so this catches a forgotten environment within hours, not a runaway
# within minutes. `destroy` removes it too.

resource "aws_budgets_budget" "cap" {
  name         = "${var.name}-cap"
  budget_type  = "COST"
  limit_amount = tostring(var.budget_limit_usd)
  limit_unit   = "USD"
  time_unit    = "MONTHLY"

  # Count only what resources cost. A support plan's monthly fee would otherwise fill the budget
  # before anything runs, and the alerts would say nothing about this environment.
  cost_types {
    include_support = false
  }

  dynamic "notification" {
    for_each = [80, 100]
    content {
      comparison_operator        = "GREATER_THAN"
      threshold                  = notification.value
      threshold_type             = "PERCENTAGE"
      notification_type          = "ACTUAL"
      subscriber_email_addresses = [var.budget_email]
    }
  }
}
