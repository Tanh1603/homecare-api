using './main.bicep'

param location = readEnvironmentVariable('AZURE_LOCATION', 'taiwannorth')
param environment = 'dev'
param vmName = 'vm-homecare-dev'
param vmSize = 'Standard_B4as_v2'
param osDiskSizeGb = 64
param adminUsername = 'homecare'
// Supply SSH public key at deploy time via env var or --parameters sshPublicKey="..."
param sshPublicKey = readEnvironmentVariable('AZURE_VM_SSH_PUBLIC_KEY', '')
// Change to a globally unique label before provisioning
param dnsLabel = readEnvironmentVariable('AZURE_DNS_LABEL', 'homecare-api-dev')
// Leave empty to keep TCP 22 closed (GitHub Actions deploys via Azure VM Run Command)
param allowedSshCidr = readEnvironmentVariable('AZURE_ALLOWED_SSH_CIDR', '')
param enableAutoShutdown = true
param autoShutdownTime = '2200'
param autoShutdownTimeZone = 'SE Asia Standard Time'
param autoShutdownNotificationEmail = readEnvironmentVariable('AZURE_NOTIFICATION_EMAIL', '')
