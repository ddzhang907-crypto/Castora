package app.castora.core

enum class Reception { Unavailable }

data class ReceiverState(val deviceName: String?, val reception: Reception, val deviceModel: String? = deviceName) {
    companion object {
        // This build has no receiver implementation. Opening the app cannot enable reception.
        fun initial(manufacturer: String?, model: String?, systemName: String? = null): ReceiverState {
            val make = manufacturer.knownValue()
            val product = model.knownValue()
            val name = when {
                make == null -> product
                product == null -> make
                product.equals(make, ignoreCase = true) ||
                    product.startsWith("$make ", ignoreCase = true) -> product
                else -> "$make $product"
            }
            return ReceiverState(systemName.knownValue() ?: name, Reception.Unavailable, name)
        }

        private fun String?.knownValue() = this?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals("unknown", ignoreCase = true)
        }
    }
}
