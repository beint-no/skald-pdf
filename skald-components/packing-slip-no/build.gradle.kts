dependencies {
    api(project(":skald-invoice-no"))
    implementation(project(":skald-barcode"))

    testImplementation("org.apache.pdfbox:pdfbox:3.0.8")
    testImplementation("com.google.zxing:core:3.6.0")
    testImplementation("com.google.zxing:javase:3.6.0")
}
