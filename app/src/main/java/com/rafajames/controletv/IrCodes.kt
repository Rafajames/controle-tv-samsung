package com.rafajames.controletv

/** Códigos IR de outras marcas (além de Samsung e LG): protocolo, aparelho, subaparelho (-1 = nenhum) e tecla → comando. */
object IrCodes {
    class Brand(val name: String, val proto: String, val dev: Int, val sub: Int, val keys: Map<String, Int>)
    val brands = listOf<Brand>()
}
