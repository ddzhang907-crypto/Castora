package app.castora.core

data class DeviceIdentity(val deviceName: String?, val deviceModel: String?) {
    companion object {
        fun from(manufacturer: String?, model: String?, systemName: String? = null): DeviceIdentity {
            val make = manufacturer.knownValue()
            val product = model.knownValue()
            val name = when {
                make == null -> product
                product == null -> make
                product.equals(make, ignoreCase = true) ||
                    product.startsWith("$make ", ignoreCase = true) -> product
                else -> "$make $product"
            }
            return DeviceIdentity(systemName.knownValue() ?: name, name)
        }

        private fun String?.knownValue() = this?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals("unknown", ignoreCase = true)
        }
    }
}
