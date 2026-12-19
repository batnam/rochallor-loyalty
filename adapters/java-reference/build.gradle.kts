plugins { application }
java { toolchain.languageVersion = JavaLanguageVersion.of(25) }
dependencies {
    implementation(project(":bank-integration-sdk"))
    implementation("com.fasterxml.jackson.core:jackson-databind:2.20.1")
}
application { mainClass = "io.github.batnam.loyalty.adapter.ReferenceAdapter" }
