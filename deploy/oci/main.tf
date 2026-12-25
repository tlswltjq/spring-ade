# OCI에 ADE를 켤 서버 하나를 만든다. create.sh가 Resource Manager에 올려 실행한다.
# 기본값은 무료 한도 안이다: https://docs.oracle.com/en-us/iaas/Content/FreeTier/freetier_topic-Always_Free_Resources.htm
terraform {
  # Resource Manager가 받는 가장 새 버전이 1.5다.
  required_version = ">= 1.5"
  required_providers {
    oci = {
      source  = "oracle/oci"
      version = "~> 9.15"
    }
  }
}

# 아래의 셋은 Resource Manager가 채운다.
variable "tenancy_ocid" { type = string }
variable "compartment_ocid" { type = string }
variable "region" { type = string }

variable "availability_domain" {
  type        = string
  description = "서버를 둘 availability domain의 이름"
}

variable "ssh_public_key" {
  type        = string
  description = "서버에 들어갈 때 쓸 SSH 공개 key"
}

variable "ocpus" {
  type    = number
  default = 2
}

variable "memory_in_gbs" {
  type    = number
  default = 12
}

variable "boot_volume_size_in_gbs" {
  type    = number
  default = 50
}

locals {
  name = "spring-ade"
  # connect.sh가 이 주소로 들어간다.
  private_ip = "10.77.0.10"
  cidr       = "10.77.0.0/24"
}

provider "oci" {
  region = var.region
}

data "oci_core_images" "ubuntu" {
  compartment_id           = var.tenancy_ocid
  operating_system         = "Canonical Ubuntu"
  operating_system_version = "24.04"
  shape                    = "VM.Standard.A1.Flex"
  state                    = "AVAILABLE"
  sort_by                  = "TIMECREATED"
  sort_order               = "DESC"
}

resource "oci_core_vcn" "ade" {
  compartment_id = var.compartment_ocid
  display_name   = local.name
  cidr_blocks    = [local.cidr]
}

resource "oci_core_internet_gateway" "ade" {
  compartment_id = var.compartment_ocid
  vcn_id         = oci_core_vcn.ade.id
  display_name   = local.name
}

resource "oci_core_route_table" "ade" {
  compartment_id = var.compartment_ocid
  vcn_id         = oci_core_vcn.ade.id
  display_name   = local.name
  route_rules {
    destination       = "0.0.0.0/0"
    network_entity_id = oci_core_internet_gateway.ade.id
  }
}

# ADE에는 로그인이 없다. 인터넷에서 들어오는 port를 하나도 열지 않는다.
resource "oci_core_security_list" "ade" {
  compartment_id = var.compartment_ocid
  vcn_id         = oci_core_vcn.ade.id
  display_name   = local.name

  egress_security_rules {
    destination = "0.0.0.0/0"
    protocol    = "all"
  }
  # SSH는 이 VCN 안에서만 받는다. Cloud Shell을 이 VCN에 연결해 들어온다.
  ingress_security_rules {
    source   = local.cidr
    protocol = "6"
    tcp_options {
      min = 22
      max = 22
    }
  }
  # port가 아니다. 보낸 packet이 너무 크다는 답이다. 막으면 큰 응답을 받다가 멈출 수 있다.
  ingress_security_rules {
    source   = "0.0.0.0/0"
    protocol = "1"
    icmp_options {
      type = 3
      code = 4
    }
  }
}

resource "oci_core_subnet" "ade" {
  compartment_id    = var.compartment_ocid
  vcn_id            = oci_core_vcn.ade.id
  display_name      = local.name
  cidr_block        = local.cidr
  route_table_id    = oci_core_route_table.ade.id
  security_list_ids = [oci_core_security_list.ade.id]
}

resource "oci_core_instance" "ade" {
  compartment_id      = var.compartment_ocid
  availability_domain = var.availability_domain
  display_name        = local.name
  shape               = "VM.Standard.A1.Flex"

  shape_config {
    ocpus         = var.ocpus
    memory_in_gbs = var.memory_in_gbs
  }

  source_details {
    source_type             = "image"
    source_id               = data.oci_core_images.ubuntu.images[0].id
    boot_volume_size_in_gbs = var.boot_volume_size_in_gbs
  }

  create_vnic_details {
    subnet_id  = oci_core_subnet.ade.id
    private_ip = local.private_ip
    # 밖으로 나갈 때 쓴다. 들어오는 것은 위의 규칙이 막는다.
    assign_public_ip = true
  }

  metadata = {
    ssh_authorized_keys = var.ssh_public_key
    user_data           = filebase64("${path.module}/cloud-init.sh")
  }

  instance_options {
    are_legacy_imds_endpoints_disabled = true
  }

  lifecycle {
    # 이것이 바뀌면 서버를 지우고 새로 만든다. 새 Ubuntu image가 나온 뒤에 다시 적용해도 작업의 기록이 사라지지 않게 한다.
    ignore_changes = [availability_domain, metadata, source_details]
  }
}

output "instance_id" {
  value = oci_core_instance.ade.id
}
