#!/bin/bash
source "$(dirname "$0")/lib.sh"; rsync -az -e "$S" root@$(ip load):/root/hz/res/ res/ && rsync -az -e "$S" --include='*.log' --exclude='*' root@$(ip load):/root/hz/ remoto-logs/
