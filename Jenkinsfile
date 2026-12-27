// Increment 1.1 pipeline: the same gates as `make ci` (ADR-0015, CLAUDE.md §9).
// Runs on an ephemeral agent; no credentials are used by these stages.
// Image build, signing (cosign + KMS) and promotion stages arrive with increment 1.7. Until then GitHub's
// CI builds and scans the parser image, without signing it (ADR-0015 amendment 2).
pipeline {
  agent { label 'psc-ephemeral' }
  options {
    timestamps()
    timeout(time: 60, unit: 'MINUTES')
    disableConcurrentBuilds()
    buildDiscarder(logRotator(numToKeepStr: '30'))
  }
  stages {
    stage('Bootstrap')     { steps { sh 'make bootstrap' } }
    stage('Lint')          { steps { sh 'make lint' } }
    stage('Test')          { steps { sh 'make test' } }
    stage('Packs')         { steps { sh 'make packs' } }
    stage('Infra policies'){ steps { sh 'make infra-check' } }
    stage('Infra code')    { steps { sh 'make iac-check' } }
    stage('DB settings')   { steps { sh 'make db-settings-check' } }
    stage('Secret scan')   { steps { sh 'make secrets' } }
    stage('SAST')          { steps { sh 'make sast' } }
    stage('SCA & config')  { steps { sh 'make sca' } }
    stage('Licence gate')  { steps { sh 'make licences' } }
    stage('SBOM')          { steps { sh 'make sbom' } }
    stage('Docs check')    { steps { sh 'make docs-check' } }
  }
  post {
    always {
      archiveArtifacts artifacts: 'build/sbom/*.json', allowEmptyArchive: true
      junit allowEmptyResults: true, testResults: 'backend/build/test-results/test/*.xml'
    }
  }
}
