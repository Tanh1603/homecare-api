targetScope = 'resourceGroup'

@description('Azure region for all resources (check Azure for Students allowed regions first).')
param location string = resourceGroup().location

@description('Environment tag (e.g. dev).')
param environment string = 'dev'

@description('Virtual Machine name.')
param vmName string = 'vm-homecare-dev'

@description('VM SKU size. Standard_B4as_v2 provides 4 vCPU and 16 GiB RAM.')
param vmSize string = 'Standard_B4as_v2'

@description('OS disk size in GiB (Standard SSD).')
@minValue(32)
@maxValue(256)
param osDiskSizeGb int = 64

@description('Admin Linux username.')
param adminUsername string = 'homecare'

@description('SSH public key for Linux admin login (never commit private keys).')
@secure()
param sshPublicKey string

@description('Globally unique DNS label for <dnsLabel>.<location>.cloudapp.azure.com.')
@minLength(3)
@maxLength(63)
param dnsLabel string

@description('Optional admin IPv4 CIDR allowed on TCP 22 (e.g. 203.0.113.10/32). Leave empty to keep SSH closed (deploys use Azure VM Run Command).')
param allowedSshCidr string = ''

@description('Enable daily auto-shutdown to save Azure for Students credits.')
param enableAutoShutdown bool = true

@description('Daily auto-shutdown time in HHmm (24h).')
param autoShutdownTime string = '2300'

@description('Timezone ID for auto-shutdown schedule.')
param autoShutdownTimeZone string = 'SE Asia Standard Time'

@description('Optional email for auto-shutdown notification (leave empty to disable email).')
param autoShutdownNotificationEmail string = ''

@description('Globally unique Azure Key Vault name (3-24 chars, lowercase alphanumeric/hyphen) for secure runtime .env delivery to the VM.')
@minLength(3)
@maxLength(24)
param keyVaultName string = 'kv-hc-${environment}-${take(uniqueString(resourceGroup().id), 8)}'

@description('Resource tags.')
param tags object = {
  project: 'homecare'
  environment: environment
  managedBy: 'bicep'
  purpose: 'thesis-dev'
}

var vnetName = 'vnet-homecare-${environment}'
var subnetName = 'snet-homecare-${environment}'
var nsgName = 'nsg-homecare-${environment}'
var pipName = 'pip-homecare-${environment}'
var nicName = 'nic-homecare-${environment}'
var cloudInitBase64 = loadFileAsBase64('cloud-init.yml')

var baseSecurityRules = [
  {
    name: 'Allow-HTTP-80'
    properties: {
      priority: 100
      direction: 'Inbound'
      access: 'Allow'
      protocol: 'Tcp'
      sourcePortRange: '*'
      destinationPortRange: '80'
      sourceAddressPrefix: '*'
      destinationAddressPrefix: '*'
    }
  }
  {
    name: 'Allow-HTTPS-443'
    properties: {
      priority: 110
      direction: 'Inbound'
      access: 'Allow'
      protocol: 'Tcp'
      sourcePortRange: '*'
      destinationPortRange: '443'
      sourceAddressPrefix: '*'
      destinationAddressPrefix: '*'
    }
  }
]

var sshSecurityRules = empty(allowedSshCidr) ? [] : [
  {
    name: 'Allow-SSH-Admin'
    properties: {
      priority: 120
      direction: 'Inbound'
      access: 'Allow'
      protocol: 'Tcp'
      sourcePortRange: '*'
      destinationPortRange: '22'
      sourceAddressPrefix: allowedSshCidr
      destinationAddressPrefix: '*'
    }
  }
]

resource nsg 'Microsoft.Network/networkSecurityGroups@2024-01-01' = {
  name: nsgName
  location: location
  tags: tags
  properties: {
    securityRules: concat(baseSecurityRules, sshSecurityRules)
  }
}

resource vnet 'Microsoft.Network/virtualNetworks@2024-01-01' = {
  name: vnetName
  location: location
  tags: tags
  properties: {
    addressSpace: {
      addressPrefixes: [
        '10.20.0.0/16'
      ]
    }
    subnets: [
      {
        name: subnetName
        properties: {
          addressPrefix: '10.20.1.0/24'
          networkSecurityGroup: {
            id: nsg.id
          }
        }
      }
    ]
  }
}

resource publicIp 'Microsoft.Network/publicIPAddresses@2024-01-01' = {
  name: pipName
  location: location
  tags: tags
  sku: {
    name: 'Standard'
  }
  properties: {
    publicIPAllocationMethod: 'Static'
    publicIPAddressVersion: 'IPv4'
    dnsSettings: {
      domainNameLabel: dnsLabel
    }
  }
}

resource nic 'Microsoft.Network/networkInterfaces@2024-01-01' = {
  name: nicName
  location: location
  tags: tags
  properties: {
    ipConfigurations: [
      {
        name: 'ipconfig1'
        properties: {
          privateIPAllocationMethod: 'Dynamic'
          subnet: {
            id: vnet.properties.subnets[0].id
          }
          publicIPAddress: {
            id: publicIp.id
          }
        }
      }
    ]
  }
}

resource vm 'Microsoft.Compute/virtualMachines@2024-03-01' = {
  name: vmName
  location: location
  tags: tags
  identity: {
    type: 'SystemAssigned'
  }
  properties: {
    hardwareProfile: {
      vmSize: vmSize
    }
    osProfile: {
      computerName: vmName
      adminUsername: adminUsername
      customData: cloudInitBase64
      linuxConfiguration: {
        disablePasswordAuthentication: true
        ssh: {
          publicKeys: [
            {
              path: '/home/${adminUsername}/.ssh/authorized_keys'
              keyData: sshPublicKey
            }
          ]
        }
      }
    }
    storageProfile: {
      imageReference: {
        publisher: 'Canonical'
        offer: 'ubuntu-24_04-lts'
        sku: 'server'
        version: 'latest'
      }
      osDisk: {
        name: '${vmName}-osdisk'
        createOption: 'FromImage'
        diskSizeGB: osDiskSizeGb
        deleteOption: 'Delete'
        managedDisk: {
          storageAccountType: 'StandardSSD_LRS'
        }
      }
    }
    networkProfile: {
      networkInterfaces: [
        {
          id: nic.id
          properties: {
            deleteOption: 'Delete'
          }
        }
      ]
    }
  }
}

resource autoShutdown 'Microsoft.DevTestLab/schedules@2018-09-15' = if (enableAutoShutdown) {
  name: 'shutdown-computevm-${vmName}'
  location: location
  tags: tags
  properties: {
    status: 'Enabled'
    taskType: 'ComputeVmShutdownTask'
    dailyRecurrence: {
      time: autoShutdownTime
    }
    timeZoneId: autoShutdownTimeZone
    targetResourceId: vm.id
    notificationSettings: {
      status: empty(autoShutdownNotificationEmail) ? 'Disabled' : 'Enabled'
      timeInMinutes: 30
      emailRecipient: empty(autoShutdownNotificationEmail) ? null : autoShutdownNotificationEmail
    }
  }
}

// Key Vault for secure secret delivery (GitHub Actions -> Key Vault -> VM Managed Identity)
var keyVaultSecretsUserRoleId = subscriptionResourceId(
  'Microsoft.Authorization/roleDefinitions',
  '4633458b-17de-408a-b874-0445c86b69e6'
)

resource keyVault 'Microsoft.KeyVault/vaults@2023-07-01' = {
  name: keyVaultName
  location: location
  tags: tags
  properties: {
    tenantId: subscription().tenantId
    sku: {
      family: 'A'
      name: 'standard'
    }
    enableRbacAuthorization: true
    enableSoftDelete: true
    softDeleteRetentionInDays: 7
    publicNetworkAccess: 'Enabled'
  }
}

resource vmKeyVaultSecretsUser 'Microsoft.Authorization/roleAssignments@2022-04-01' = {
  name: guid(keyVault.id, vm.id, keyVaultSecretsUserRoleId)
  scope: keyVault
  properties: {
    roleDefinitionId: keyVaultSecretsUserRoleId
    principalId: vm.identity.principalId
    principalType: 'ServicePrincipal'
  }
}

output vmName string = vm.name
output publicIpAddress string = publicIp.properties.ipAddress
output fqdn string = publicIp.properties.dnsSettings.fqdn
output resourceGroupName string = resourceGroup().name
output httpsBaseUrl string = 'https://${publicIp.properties.dnsSettings.fqdn}'
output keyVaultName string = keyVault.name
output keyVaultUri string = keyVault.properties.vaultUri
