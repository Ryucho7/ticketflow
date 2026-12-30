# 이 디렉터리의 상태 파일은 개인 PC에만 두고, 전용 스택만 변경한다.
terraform {
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "5.100.0"
    }
  }
}
provider "aws" {
  region = "ap-southeast-2"
}
# 정적 템플릿의 두 코드 블록만 들여쓰기를 보존해 주입한다.
resource "aws_cloudformation_stack" "ticket" {
  name          = "ryucho7-ticketflow"
  parameters    = { RuntimeHash = var.runtime_hash }
  capabilities  = ["CAPABILITY_IAM"]
  template_body = replace(replace(file("${path.module}/ticket.yaml"), "RELAY_SOURCE", indent(10, file("${path.module}/edge.py"))), "INSTALL_SCRIPT", indent(10, file("${path.module}/install.sh")))
  lifecycle { prevent_destroy = true }
}
output "api" { value = aws_cloudformation_stack.ticket.outputs["ApiUrl"] }

variable "runtime_hash" { type = string }
