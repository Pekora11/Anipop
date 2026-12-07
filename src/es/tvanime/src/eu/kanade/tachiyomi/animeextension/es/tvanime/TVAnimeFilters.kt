package eu.kanade.tachiyomi.animeextension.es.tvanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import keiyoushi.utils.firstInstanceOrNull

object TVAnimeFilters {

    data class SearchParams(
        val type: String = "",
        val genre: String = "",
        val status: String = "",
        val sort: String = "",
    )

    internal fun getSearchParameters(filters: AnimeFilterList): SearchParams {
        if (filters.isEmpty()) return SearchParams()

        val type = filters.firstInstanceOrNull<TypeFilter>()?.state
            ?.let { TYPES.getOrNull(it)?.second }
            .orEmpty()
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.state
            ?.let { GENRES.getOrNull(it)?.second }
            .orEmpty()
        val status = filters.firstInstanceOrNull<StatusFilter>()?.state
            ?.let { STATUS.getOrNull(it)?.second }
            .orEmpty()
        val sort = filters.firstInstanceOrNull<SortFilter>()?.state
            ?.let { SORT.getOrNull(it)?.second }
            .orEmpty()

        return SearchParams(type, genre, status, sort)
    }

    val FILTER_LIST get() = AnimeFilterList(
        AnimeFilter.Header("La búsqueda por texto ignora los filtros"),
        TypeFilter(),
        GenreFilter(),
        StatusFilter(),
        SortFilter(),
    )

    class TypeFilter : AnimeFilter.Select<String>("Tipo", TYPES.map { it.first }.toTypedArray())
    class GenreFilter : AnimeFilter.Select<String>("Género", GENRES.map { it.first }.toTypedArray())
    class StatusFilter : AnimeFilter.Select<String>("Estado", STATUS.map { it.first }.toTypedArray())
    class SortFilter : AnimeFilter.Select<String>("Orden", SORT.map { it.first }.toTypedArray())

    private val TYPES = arrayOf(
        Pair("Todos", ""),
        Pair("Especial", "Especial"),
        Pair("ONA", "ONA"),
        Pair("OVA", "OVA"),
        Pair("Película", "Película"),
        Pair("TV Anime", "TV Anime"),
    )

    private val STATUS = arrayOf(
        Pair("Todos", ""),
        Pair("En emisión", "airing"),
        Pair("Finalizado", "finished"),
        Pair("Próximamente", "upcoming"),
    )

    private val SORT = arrayOf(
        Pair("Predeterminado", ""),
        Pair("Nombre", "title"),
        Pair("Mejor valorados", "rating"),
        Pair("Más antiguos", "oldest"),
        Pair("Más recientes", "newest"),
    )

    private val GENRES = arrayOf(
        Pair("Todos", ""),
        Pair("3D", "3d"),
        Pair("Acción", "accion"),
        Pair("Ahegao", "ahegao"),
        Pair("Anal", "anal"),
        Pair("Antropomórfico", "antropomorfico"),
        Pair("Artes Marciales", "artes-marciales"),
        Pair("Aventura", "aventura"),
        Pair("Bondage", "bondage"),
        Pair("Carreras", "carreras"),
        Pair("Casadas", "casadas"),
        Pair("Chikan", "chikan"),
        Pair("Ciencia Ficción", "ciencia-ficcion"),
        Pair("Comedia", "comedia"),
        Pair("Deportes", "deportes"),
        Pair("Detectives", "detectives"),
        Pair("Drama", "drama"),
        Pair("Ecchi", "ecchi"),
        Pair("Elenco Adulto", "elenco-adulto"),
        Pair("Elfas", "elfas"),
        Pair("Enfermeras", "enfermeras"),
        Pair("Escolares", "escolares"),
        Pair("Espacial", "espacial"),
        Pair("Fantasía", "fantasia"),
        Pair("Futanari", "futanari"),
        Pair("Gal", "gal"),
        Pair("Gore", "gore"),
        Pair("Gourmet", "gourmet"),
        Pair("Hardcore", "hardcore"),
        Pair("Harem", "harem"),
        Pair("Histórico", "historico"),
        Pair("Idols (Hombre)", "idols-hombre"),
        Pair("Idols (Mujer)", "idols-mujer"),
        Pair("Incesto", "incesto"),
        Pair("Infantil", "infantil"),
        Pair("Isekai", "isekai"),
        Pair("Josei", "josei"),
        Pair("Juegos Estrategia", "juegos-estrategia"),
        Pair("Juegos Sexuales", "juegos-sexuales"),
        Pair("Mahou Shoujo", "mahou-shoujo"),
        Pair("Maids", "maids"),
        Pair("Mecha", "mecha"),
        Pair("Milfs", "milfs"),
        Pair("Militar", "militar"),
        Pair("Misterio", "misterio"),
        Pair("Mitología", "mitologia"),
        Pair("Música", "musica"),
        Pair("Netorare", "netorare"),
        Pair("Ninfomanía", "ninfomania"),
        Pair("Ninjas", "ninjas"),
        Pair("Orgías", "orgias"),
        Pair("Oyakodon", "oyakodon"),
        Pair("Paizuri", "paizuri"),
        Pair("Parodia", "parodia"),
        Pair("Petit", "petit"),
        Pair("Psicológico", "psicologico"),
        Pair("Recuentos de la Vida", "recuentos-de-la-vida"),
        Pair("Romance", "romance"),
        Pair("Samurai", "samurai"),
        Pair("Seinen", "seinen"),
        Pair("Shota", "shota"),
        Pair("Shoujo", "shoujo"),
        Pair("Shoujo Ai", "shoujo-ai"),
        Pair("Shounen", "shounen"),
        Pair("Shounen Ai", "shounen-ai"),
        Pair("Sobrenatural", "sobrenatural"),
        Pair("Softcore", "softcore"),
        Pair("Succubus", "succubus"),
        Pair("Superpoderes", "superpoderes"),
        Pair("Suspenso", "suspenso"),
        Pair("Teacher", "teacher"),
        Pair("Tentáculos", "tentaculos"),
        Pair("Terror", "terror"),
        Pair("Tetonas", "tetonas"),
        Pair("Threesome", "threesome"),
        Pair("Vampiros", "vampiros"),
        Pair("Vanilla", "vanilla"),
        Pair("Violación", "violacion"),
        Pair("Vírgenes", "virgenes"),
        Pair("Yaoi", "yaoi"),
        Pair("Yuri", "yuri"),
    )
}
