#!/usr/bin/env bash
# OCI에 ADE를 켤 서버를 만든다. OCI Console의 Cloud Shell에서 실행한다. 순서는 docs/oci.md에 있다.
#   git clone https://github.com/tlswltjq/spring-ade.git && spring-ade/deploy/oci/create.sh
# 자리가 없어 실패했으면 다시 실행한다. 이미 만든 서버는 건드리지 않는다.
set -euo pipefail

NAME=spring-ade
KEY=$HOME/.ssh/spring-ade
cd "$(dirname "$0")"

fail() { printf '%s\n' "$*" >&2; exit 1; }

[[ -n ${OCI_TENANCY:-} ]] || fail "OCI Console의 Cloud Shell에서 실행합니다."
COMPARTMENT=${ADE_COMPARTMENT:-$OCI_TENANCY}

# 무료 한도는 home region에만 있다.
REGION=$(oci iam region-subscription list | jq -r '.data[] | select(."is-home-region") | ."region-name"')
[[ -n $REGION ]] || fail "home region을 찾지 못했습니다."
oci() { command oci --region "$REGION" "$@"; }

echo "region: $REGION"
# CLI는 찾은 것이 없으면 아무것도 적지 않는다.
instance=$(oci compute instance list --compartment-id "$COMPARTMENT" --display-name "$NAME" --all \
    | jq -r '.data[]? | select(."lifecycle-state" | IN("TERMINATED", "TERMINATING") | not) | .id')
if [[ -n $instance ]]; then
    fail "이미 만든 서버가 있습니다. 들어가려면 connect.sh를, 지우려면 docs/oci.md의 '지우기'를 봅니다."
fi

# 무료 한도는 계정 전체의 합이다. 이미 쓰는 것이 있으면 이 서버에 돈이 나갈 수 있다.
used=$(oci search resource structured-search --limit 100 \
    --query-text "query instance, bootvolume, volume resources where lifecycleState != 'TERMINATED' && lifecycleState != 'TERMINATING'" \
    | jq -r '.data.items[]? | "  \(."resource-type")  \(."display-name")  \(."lifecycle-state" // "")"') || used="  (찾아보지 못했습니다. Console에서 직접 확인합니다.)"
if [[ -n $used ]]; then
    printf '\n이미 쓰는 서버나 디스크가 있습니다.\n%s\n\n' "$used"
    echo "무료 한도(ARM 2 OCPU와 memory 12GB, 디스크 200GB)는 계정 전체의 합입니다. 넘으면 유료 계정에서는 돈이 나가고 무료 계정에서는 실패합니다."
fi
echo "만들 것: ARM 서버 하나(2 OCPU, memory 12GB, 디스크 50GB)와 network. 다른 것이 없으면 무료 한도 안입니다."
read -r -p "만들까요? (y/N): " reply
[[ $reply == [yY]* ]] || fail "만들지 않았습니다."

if [[ ! -f $KEY ]]; then
    mkdir -p "$HOME/.ssh"
    chmod 700 "$HOME/.ssh"
    # Cloud Shell은 FIPS mode라 ed25519를 만들지 못한다.
    ssh-keygen -q -t rsa -b 4096 -N '' -C "$NAME" -f "$KEY"
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
python3 -m zipfile -c "$work/stack.zip" main.tf cloud-init.sh

# 아래에서 stack의 설정을 바꿔 적용한다. 다른 stack을 고르면 그것이 만든 것이 지워지므로 이름을 직접 비교한다.
stack=$(oci resource-manager stack list --compartment-id "$COMPARTMENT" --lifecycle-state ACTIVE --all \
    | jq -r --arg name "$NAME" '.data[]? | select(."display-name" == $name) | .id')
[[ $stack != *$'\n'* ]] || fail "이름이 $NAME 인 stack이 여럿입니다. Console의 Resource Manager에서 하나만 남깁니다."
domains=$(oci iam availability-domain list --compartment-id "$OCI_TENANCY" | jq -r '.data[].name')
[[ -n $domains ]] || fail "availability domain을 찾지 못했습니다."

for domain in $domains; do
    jq -n --arg tenancy "$OCI_TENANCY" --arg compartment "$COMPARTMENT" --arg region "$REGION" --arg domain "$domain" --arg key "$(< "$KEY.pub")" \
        '{tenancy_ocid: $tenancy, compartment_ocid: $compartment, region: $region, availability_domain: $domain, ssh_public_key: $key}' > "$work/variables.json"
    if [[ -z $stack ]]; then
        stack=$(oci resource-manager stack create --compartment-id "$COMPARTMENT" --display-name "$NAME" --terraform-version 1.5.x \
            --config-source "$work/stack.zip" --variables "file://$work/variables.json" --wait-for-state ACTIVE | jq -r .data.id)
    else
        oci resource-manager stack update --stack-id "$stack" --force \
            --config-source "$work/stack.zip" --variables "file://$work/variables.json" --wait-for-state ACTIVE > /dev/null
    fi

    echo "$domain 에 만듭니다. 5분쯤 걸립니다."
    oci resource-manager job create-apply-job --stack-id "$stack" --execution-plan-strategy AUTO_APPROVED \
        --wait-for-state SUCCEEDED --wait-for-state FAILED --wait-for-state CANCELED --max-wait-seconds 1800 > "$work/job.json"
    if [[ $(jq -r '.data."lifecycle-state"' "$work/job.json") == SUCCEEDED ]]; then
        # 지웠다가 다시 만들면 주소는 같고 서버의 key는 다르다.
        rm -f "$KEY.known_hosts"
        cat <<'EOF'

서버를 만들었습니다. 이제 그 안에서 설치가 돕니다(10분쯤).

  1. Cloud Shell 창 위의 Network를 누르고 Ephemeral Private Network Setup을 고릅니다.
  2. VCN과 subnet에서 spring-ade를 고르고 연결합니다.
  3. spring-ade/deploy/oci/connect.sh 를 실행합니다.
EOF
        exit 0
    fi

    oci resource-manager job get-job-logs-content --job-id "$(jq -r .data.id "$work/job.json")" | jq -r '.data // empty' > "$work/log.txt"
    if ! grep -qiE 'out of (host )?capacity' "$work/log.txt"; then
        tail -n 30 "$work/log.txt"
        fail "만들지 못했습니다. 위의 이유를 봅니다. 고친 뒤 다시 실행하면 이어서 만듭니다."
    fi
    echo "$domain 에 지금 무료 서버의 자리가 없습니다."
done
fail "나중에 다시 실행합니다. 자리는 수시로 납니다. 만들다 만 network는 그대로 두면 이어서 쓰고, 돈이 들지 않습니다."
