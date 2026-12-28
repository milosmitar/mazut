package com.tarmi.mazut

/**
 * Link ka sajtu koji se otvara u pregledaču. `DOWNLOAD_SONGS` je definisan
 * posebno u `src/dev` i `src/prod`: u prod verziji je null, pa ni adresa ni
 * natpis ne ulaze u paket koji ide na Play.
 */
data class ExternalLink(val label: String, val url: String)
