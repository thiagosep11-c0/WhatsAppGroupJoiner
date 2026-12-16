package com.groupjoiner

import java.util.Calendar

/** Fases do processo. */
object Phase {
    const val JOIN = "JOIN"           // entrada nos grupos
    const val MESSAGES = "MESSAGES"   // envio de mensagens
    const val APPROVAL = "APPROVAL"   // verificação de pedidos aprovados

    fun label(p: String): String = when (p) {
        JOIN -> "ENTRADA"
        // a rodada pela lista de conversas é uma fase de mensagens que anda pela lista do WhatsApp (sem links)
        MESSAGES -> RunRuntime.lista?.let { if (it.test) "PELA LISTA (TESTE)" else "PELA LISTA" } ?: "MENSAGENS"
        APPROVAL -> "VERIFICAÇÃO"
        else -> p
    }
}

/**
 * Retrato do processo em andamento, salvo a cada passo.
 * Com ele o app (ou o vigia) sabe em que FASE e em que grupo estava, mesmo depois de qualquer parada.
 */
data class RunSnapshot(
    val active: Boolean,
    val phase: String,
    val links: List<String>,
    val statuses: List<String>,   // mesmo tamanho de links ("" = ainda não processado)
    val index: Int,               // grupo em andamento (etapa GROUP) ou o próximo (etapa WAIT)
    val stage: String,            // "GROUP" = grupo em andamento; "WAIT" = esperando o próximo
    val groupSeq: Long,           // identifica o grupo em andamento (descarta resultados velhos)
    val attempt: Int,             // tentativa atual do grupo
    val message: String,
    val pkg: String,
    val progressAt: Long,         // último sinal de vida
    val expectedBy: Long,         // até quando o próximo sinal deve chegar (o vigia cobra depois disso)
    val pauseReason: String,      // "" = rodando
    val startedAt: Long
)

/** Linha curta para a notificação e a tela: fase, posição, contagens e (se houver) o motivo da pausa. */
fun RunSnapshot.summaryLine(): String {
    val total = links.size
    val pos = minOf(index + 1, total)
    val ok = statuses.count { it == "joined" || it == "message_sent" || it == "already_member" }
    val wait = statuses.count { it == "requested" || it == "pending" }
    val bad = statuses.count { it == "invalid" || it == "error" || it == "error_env" || it == "admin_only" }
    val base = "${Phase.label(phase)} · $pos/$total · ✅$ok ⏳$wait ❌$bad"
    return if (pauseReason.isNotEmpty()) "⚠ $pauseReason — $base" else base
}

/**
 * Rodada PELA LISTA de conversas (painel, feat 10): o app desce a lista do WhatsApp até o fim, entra na ÚLTIMA conversa e age;
 * depois pega a nova última, e assim por diante, até a data de corte. Grupo em que dá para escrever recebe a
 * mensagem; grupo em que só admin envia: sai e apaga; comunidade: sai; conversa com pessoa: a pergunta (uma vez só por pessoa).
 * Data de corte (feat 11): as conversas de N dias antes de hoje (2 a 5) e as mais antigas entram; as mais novas ficam como
 * estão. N = 2 é o jeito de antes (para nas conversas de ontem). A data é fixada quando a rodada começa.
 */
data class ListaOpts(
    val test: Boolean,      // só testar: entra, olha e diz o que faria, sem enviar nem sair de nada
    val leave: Boolean,     // sair (e apagar) dos grupos em que só admin envia e sair das comunidades
    val persons: Boolean,   // mandar a pergunta nas conversas com pessoas
    val ask: String,        // a pergunta para as pessoas
    val dias: Int = 2,      // entram as conversas de N dias antes de hoje e as mais antigas (2 = para nas de ontem)
    val corte: Int = 0      // essa data como aaaammdd, fixada no começo da rodada (0 = conta a partir de hoje)
)

/** Datas da rodada pela lista (aaaammdd, no relógio do celular). */
object ListaData {
    val NOMES = arrayOf("domingo", "segunda", "terça", "quarta", "quinta", "sexta", "sábado")

    fun ymd(c: Calendar): Int = c.get(Calendar.YEAR) * 10000 + (c.get(Calendar.MONTH) + 1) * 100 + c.get(Calendar.DAY_OF_MONTH)

    /** Hoje menos [dias] dias, como aaaammdd. */
    fun hojeMenos(dias: Int): Int {
        val c = Calendar.getInstance()
        c.add(Calendar.DAY_OF_YEAR, -dias)
        return ymd(c)
    }

    /** A data de corte da rodada: a fixada no começo ou, se não houver, N dias antes de hoje. */
    fun corte(o: ListaOpts?): Int = if (o != null && o.corte > 0) o.corte else hojeMenos(o?.dias ?: 2)

    /** "sábado 12/12" */
    fun texto(ymd: Int): String {
        if (ymd <= 0) return "?"
        val c = Calendar.getInstance()
        c.clear()
        c.set(ymd / 10000, (ymd / 100) % 100 - 1, ymd % 100)
        return NOMES[c.get(Calendar.DAY_OF_WEEK) - 1] + " " + String.format(java.util.Locale.ROOT, "%02d/%02d", ymd % 100, (ymd / 100) % 100)
    }
}

/** Dados que valem enquanto o processo do app estiver vivo (a tela do app pode morrer, isto não). */
object RunRuntime {
    @Volatile var lista: ListaOpts? = null     // rodada pela lista de conversas em andamento (null = rodada de sempre, pelos links)
    @Volatile var currentLink: String? = null
    @Volatile var currentPkg: String = ""      // WhatsApp (normal ou Business) que está tratando o grupo atual
    @Volatile var leftChatOk: Boolean = true   // false = não deu para confirmar que saímos do chat anterior (o próximo grupo não escreve às cegas)
    @Volatile var mentionNote: String = ""     // o que aconteceu com a marcação @todos no grupo atual (vai para o registro)
    @Volatile var mentionDumps: Int = 0        // quantos diagnósticos da marcação já foram gravados nesta sessão (máx. 3)
    @Volatile var mentionOk: Int = 0           // marcações @todos que deram certo nesta rodada (vai para o painel online)
    @Volatile var mentionTotal: Int = 0        // grupos em que a marcação @todos foi tentada nesta rodada
    @Volatile var step: String = ""            // o que o app está fazendo agora (aparece no painel online)
    @Volatile var stopNote: String = ""        // motivo de uma pausa pedida pelo serviço (foto, WhatsApp banido...)
    @Volatile var scanning: Boolean = false    // escaneamento das conversas em andamento
    @Volatile var groupSeq: Long = 0L
    @Volatile var groupDone: Boolean = true
    // a falha desta conversa foi numa comunidade RECONHECIDA (não deu para sair nem arquivar): não conta para a pausa das
    // 5 conversas seguidas que não reconheci (o Registro diz o motivo)
    @Volatile var listComFalha: Boolean = false

    /** De quantos em quantos grupos seguidos sem resposta o app pergunta (painel ligado) ou pausa (sem painel). */
    const val NORESP_LIMIT = 20
    @Volatile var askNoResp: Int = 0           // pergunta aberta no painel: quantos grupos seguidos ficaram sem resposta (0 = nenhuma)
    @Volatile var askNoRespAt: Long = 0L       // quando a pergunta foi feita (o painel e o Telegram não repetem o mesmo aviso)
}
