// ChamaCore on Azure:
// - Container Apps for the API;
// - PostgreSQL Flexible Server on a private network;
// - Event Hubs as the Kafka broker;
// - Key Vault for secrets, read through a managed identity.
// Deploy: az deployment group create -g <rg> -f infra/main.bicep -p infra/main.bicepparam

targetScope = 'resourceGroup'

@description('Short name used in resource names.')
@minLength(3)
@maxLength(12)
param name string = 'chamacore'

param location string = resourceGroup().location

@description('Container image, e.g. ghcr.io/honestke/chamacore:<sha>.')
param image string

@description('OIDC issuer that signs user tokens (Keycloak, Entra ID, Auth0...).')
param oidcIssuerUri string

param mpesaShortcode string

@secure()
@description('PostgreSQL administrator password. Kept in Key Vault; the app reads it from there.')
param databasePassword string

@secure()
@minLength(32)
@description('Random token in the M-Pesa callback URL registered with Safaricom.')
param mpesaCallbackToken string

var suffix = uniqueString(resourceGroup().id)
// Event Hubs' Kafka endpoint is the namespace host name, without scheme or port.
var kafkaHost = replace(replace(eventHubs.properties.serviceBusEndpoint, 'https://', ''), ':443/', '')
var tags = {
  app: 'chamacore'
}

// ------------------------------------------------------------------ identity and logs
resource identity 'Microsoft.ManagedIdentity/userAssignedIdentities@2023-01-31' = {
  name: '${name}-id'
  location: location
  tags: tags
}

resource logs 'Microsoft.OperationalInsights/workspaces@2023-09-01' = {
  name: '${name}-logs'
  location: location
  tags: tags
  properties: {
    sku: { name: 'PerGB2018' }
    retentionInDays: 90
  }
}

// ------------------------------------------------------------------ network
resource vnet 'Microsoft.Network/virtualNetworks@2024-05-01' = {
  name: '${name}-vnet'
  location: location
  tags: tags
  properties: {
    addressSpace: { addressPrefixes: ['10.40.0.0/16'] }
    subnets: [
      {
        name: 'apps'
        properties: {
          addressPrefix: '10.40.0.0/23'
          delegations: [{ name: 'apps', properties: { serviceName: 'Microsoft.App/environments' } }]
        }
      }
      {
        name: 'database'
        properties: {
          addressPrefix: '10.40.2.0/24'
          delegations: [{ name: 'postgres', properties: { serviceName: 'Microsoft.DBforPostgreSQL/flexibleServers' } }]
        }
      }
    ]
  }
}

resource dbDns 'Microsoft.Network/privateDnsZones@2020-06-01' = {
  name: '${name}.private.postgres.database.azure.com'
  location: 'global'
  tags: tags
}

resource dbDnsLink 'Microsoft.Network/privateDnsZones/virtualNetworkLinks@2020-06-01' = {
  parent: dbDns
  name: 'vnet'
  location: 'global'
  properties: {
    registrationEnabled: false
    virtualNetwork: { id: vnet.id }
  }
}

// ------------------------------------------------------------------ database (private only)
resource postgres 'Microsoft.DBforPostgreSQL/flexibleServers@2024-08-01' = {
  name: '${name}-pg-${suffix}'
  location: location
  tags: tags
  sku: {
    name: 'Standard_B2s'
    tier: 'Burstable'
  }
  properties: {
    version: '17'
    administratorLogin: 'chamaadmin'
    administratorLoginPassword: databasePassword
    storage: { storageSizeGB: 32, autoGrow: 'Enabled' }
    backup: { backupRetentionDays: 35, geoRedundantBackup: 'Disabled' }
    network: {
      delegatedSubnetResourceId: vnet.properties.subnets[1].id
      privateDnsZoneArmResourceId: dbDns.id
      publicNetworkAccess: 'Disabled'
    }
    highAvailability: { mode: 'Disabled' }
  }
  dependsOn: [dbDnsLink]
}

resource database 'Microsoft.DBforPostgreSQL/flexibleServers/databases@2024-08-01' = {
  parent: postgres
  name: 'chamacore'
}

resource requireTls 'Microsoft.DBforPostgreSQL/flexibleServers/configurations@2024-08-01' = {
  parent: postgres
  name: 'require_secure_transport'
  properties: { value: 'on', source: 'user-override' }
}

// ------------------------------------------------------------------ Kafka (Event Hubs)
resource eventHubs 'Microsoft.EventHub/namespaces@2024-01-01' = {
  name: '${name}-eh-${suffix}'
  location: location
  tags: tags
  sku: { name: 'Standard', tier: 'Standard', capacity: 1 }
  properties: {
    kafkaEnabled: true
    minimumTlsVersion: '1.2'
    disableLocalAuth: false
  }
}

resource eventsTopic 'Microsoft.EventHub/namespaces/eventhubs@2024-01-01' = {
  parent: eventHubs
  name: 'chama.events'
  properties: {
    partitionCount: 3
    messageRetentionInDays: 7
  }
}

resource appAccess 'Microsoft.EventHub/namespaces/eventhubs/authorizationRules@2024-01-01' = {
  parent: eventsTopic
  name: 'chamacore-app'
  properties: { rights: ['Send', 'Listen'] }
}

// ------------------------------------------------------------------ secrets
resource vault 'Microsoft.KeyVault/vaults@2023-07-01' = {
  name: '${name}-kv-${take(suffix, 8)}'
  location: location
  tags: tags
  properties: {
    tenantId: subscription().tenantId
    sku: { family: 'A', name: 'standard' }
    enableRbacAuthorization: true
    enableSoftDelete: true
    softDeleteRetentionInDays: 90
    enablePurgeProtection: true
    publicNetworkAccess: 'Enabled'
  }
}

resource dbPasswordSecret 'Microsoft.KeyVault/vaults/secrets@2023-07-01' = {
  parent: vault
  name: 'database-password'
  properties: { value: databasePassword }
}

resource mpesaTokenSecret 'Microsoft.KeyVault/vaults/secrets@2023-07-01' = {
  parent: vault
  name: 'mpesa-callback-token'
  properties: { value: mpesaCallbackToken }
}

resource eventHubsSecret 'Microsoft.KeyVault/vaults/secrets@2023-07-01' = {
  parent: vault
  name: 'eventhubs-connection-string'
  properties: { value: appAccess.listKeys().primaryConnectionString }
}

// The app's identity may read secrets, and nothing else.
var keyVaultSecretsUser = subscriptionResourceId('Microsoft.Authorization/roleDefinitions', '4633458b-17de-408a-b874-0445c86b69e6')

resource secretsReader 'Microsoft.Authorization/roleAssignments@2022-04-01' = {
  scope: vault
  name: guid(vault.id, identity.id, keyVaultSecretsUser)
  properties: {
    roleDefinitionId: keyVaultSecretsUser
    principalId: identity.properties.principalId
    principalType: 'ServicePrincipal'
  }
}

// ------------------------------------------------------------------ the app
resource environment 'Microsoft.App/managedEnvironments@2024-03-01' = {
  name: '${name}-env'
  location: location
  tags: tags
  properties: {
    vnetConfiguration: {
      infrastructureSubnetId: vnet.properties.subnets[0].id
      internal: false
    }
    appLogsConfiguration: {
      destination: 'log-analytics'
      logAnalyticsConfiguration: {
        customerId: logs.properties.customerId
        sharedKey: logs.listKeys().primarySharedKey
      }
    }
  }
}

resource app 'Microsoft.App/containerApps@2024-03-01' = {
  name: name
  location: location
  tags: tags
  identity: {
    type: 'UserAssigned'
    userAssignedIdentities: { '${identity.id}': {} }
  }
  properties: {
    managedEnvironmentId: environment.id
    configuration: {
      activeRevisionsMode: 'Single'
      ingress: {
        external: true
        targetPort: 8080
        transport: 'http'
        allowInsecure: false
      }
      secrets: [
        { name: 'database-password', keyVaultUrl: dbPasswordSecret.properties.secretUri, identity: identity.id }
        { name: 'mpesa-callback-token', keyVaultUrl: mpesaTokenSecret.properties.secretUri, identity: identity.id }
        { name: 'eventhubs-connection-string', keyVaultUrl: eventHubsSecret.properties.secretUri, identity: identity.id }
      ]
    }
    template: {
      containers: [
        {
          name: 'api'
          image: image
          resources: { cpu: json('1.0'), memory: '2Gi' }
          env: [
            { name: 'SPRING_PROFILES_ACTIVE', value: 'azure' }
            { name: 'DATABASE_URL', value: 'jdbc:postgresql://${postgres.properties.fullyQualifiedDomainName}:5432/chamacore?sslmode=verify-full' }
            { name: 'DATABASE_USER', value: 'chamaadmin' }
            { name: 'DATABASE_PASSWORD', secretRef: 'database-password' }
            { name: 'KAFKA_BOOTSTRAP_SERVERS', value: '${kafkaHost}:9093' }
            { name: 'EVENTHUBS_CONNECTION_STRING', secretRef: 'eventhubs-connection-string' }
            { name: 'OIDC_ISSUER_URI', value: oidcIssuerUri }
            { name: 'MPESA_SHORTCODE', value: mpesaShortcode }
            { name: 'MPESA_CALLBACK_TOKEN', secretRef: 'mpesa-callback-token' }
          ]
          probes: [
            { type: 'Liveness', httpGet: { path: '/actuator/health/liveness', port: 8081 }, initialDelaySeconds: 20, periodSeconds: 10 }
            { type: 'Readiness', httpGet: { path: '/actuator/health/readiness', port: 8081 }, periodSeconds: 5 }
          ]
        }
      ]
      scale: {
        minReplicas: 1
        maxReplicas: 5
        rules: [{ name: 'http', http: { metadata: { concurrentRequests: '50' } } }]
      }
    }
  }
  dependsOn: [secretsReader, database, requireTls]
}

output url string = 'https://${app.properties.configuration.ingress.fqdn}'
output mpesaConfirmationUrl string = 'https://${app.properties.configuration.ingress.fqdn}/mpesa/c2b/<token>/confirmation'
