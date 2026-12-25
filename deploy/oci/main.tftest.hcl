# OCI를 부르지 않고 만들 것의 값만 확인한다. Terraform 1.7 이상에서 terraform test로 돌린다.
mock_provider "oci" {
  mock_data "oci_core_images" {
    defaults = { images = [{ id = "ocid1.image.test" }] }
  }
}

variables {
  tenancy_ocid        = "ocid1.tenancy.test"
  compartment_ocid    = "ocid1.compartment.test"
  region              = "ap-osaka-1"
  availability_domain = "AD-1"
  ssh_public_key      = "ssh-ed25519 test"
}

run "free_and_closed" {
  command = plan

  assert {
    condition     = oci_core_instance.ade.shape == "VM.Standard.A1.Flex" && oci_core_instance.ade.shape_config[0].ocpus == 2 && oci_core_instance.ade.shape_config[0].memory_in_gbs == 12
    error_message = "무료 한도는 A1 2 OCPU와 memory 12GB다."
  }
  assert {
    condition     = tonumber(oci_core_instance.ade.source_details[0].boot_volume_size_in_gbs) == 50
    error_message = "디스크는 50GB다."
  }
  assert {
    condition     = alltrue([for rule in oci_core_security_list.ade.ingress_security_rules : rule.protocol == "1" || rule.source == "10.77.0.0/24"])
    error_message = "인터넷에 port를 열면 안 된다. ADE에는 로그인이 없다."
  }
  assert {
    condition     = strcontains(base64decode(oci_core_instance.ade.metadata.user_data), "deploy/install.sh") && oci_core_instance.ade.metadata.ssh_authorized_keys == "ssh-ed25519 test"
    error_message = "처음 켤 때 설치하고, 넘긴 key로 들어갈 수 있어야 한다."
  }
}
