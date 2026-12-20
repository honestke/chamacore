using 'main.bicep'

param name = 'chamacore'
param image = 'ghcr.io/honestke/chamacore:latest'
param oidcIssuerUri = 'https://id.example.co.ke/realms/chamacore'
param mpesaShortcode = '600000'
// Secrets come from the pipeline or Key Vault, never from this file.
param databasePassword = readEnvironmentVariable('CHAMACORE_DB_PASSWORD')
param mpesaCallbackToken = readEnvironmentVariable('CHAMACORE_MPESA_TOKEN')
