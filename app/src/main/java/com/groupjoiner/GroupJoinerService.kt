package com.groupjoiner

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.text.Normalizer
import java.util.Calendar
import kotlin.random.Random

class GroupJoinerService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var isActive = false
    private var isSendingMessage = false
    private var isCheckingApproval = false
    private var messageToSend = ""
    private var photoPlanned = false   // esta fase manda uma foto em cada grupo
    // Texto como LEGENDA da foto: primeiro o app escreve o texto no campo do chat e só depois coloca a foto (pelo teclado do
    // On Groups); o WhatsApp leva o texto que está no campo para a legenda da prévia e sai tudo numa mensagem só.
    private var captionMode = false
    private var textFirst = false      // neste grupo o texto vai (ou já foi) escrito no campo do chat ANTES da foto
    private var captionState = -1      // legenda na prévia: -1 = ainda não lida, 0 = não deu para ler, 1 = igual ao texto, 2 = vazia,
                                       // 3 = apagada (não conferia com o texto)
    private var captionClears = 0      // tentativas de apagar uma legenda que não conferia com o texto
    private var captionLooks = 0       // olhadas a mais na prévia esperando o texto aparecer na legenda
    private var draftToClear = false   // pode ter ficado texto nosso no campo do chat sem enviar: ao sair do grupo, apaga
    private var humanTyping = true
    private var typingWpm = 70
    private var hasReturned = false
    private var timeoutRunnable: Runnable? = null
    private var checkRunnable: Runnable? = null
    private var typingRunnable: Runnable? = null
    private var activeSeq = 0L

    companion object {
        var serviceInstance: GroupJoinerService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInstance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    // --- Funções públicas chamadas pelo MainActivity ---

    fun setWaiting(waiting: Boolean) {
        isActive = waiting
        hasReturned = false
        cancelAll()
        if (waiting) {
            activeSeq = RunRuntime.groupSeq
            textFirst = false             // grupo novo: nada escrito, nenhuma legenda em andamento
            captionState = -1
            captionClears = 0
            draftToClear = false
            RunRuntime.mentionNote = ""   // grupo novo: a marcação @todos começa do zero
            RunRuntime.step = "esperando o WhatsApp abrir o grupo"
            mentionTried = false
            mentionVia = 0
            scheduleCheck(5000L, 1)
            timeoutRunnable = Runnable {
                if (isActive) safeFinish(failureStatus())
            }
            handler.postDelayed(timeoutRunnable!!, 20_000L)
        }
    }

    // human = digitar palavra por palavra (como gente); wpm = palavras por minuto; photo = mandar uma foto em cada grupo;
    // caption = o texto vai como LEGENDA da foto (texto escrito primeiro, foto depois: uma mensagem só); sem caption o texto
    // vai logo depois da foto
    fun setMessageMode(message: String, human: Boolean = true, wpm: Int = 70, photo: Boolean = false, caption: Boolean = false) {
        isSendingMessage = true
        messageToSend = message
        humanTyping = human
        typingWpm = wpm
        photoPlanned = photo
        captionMode = caption
    }

    fun clearMessageMode() {
        isSendingMessage = false
        messageToSend = ""
        photoPlanned = false
        captionMode = false
        textFirst = false
        captionState = -1
        KeyboardBridge.pending = null
        imeRestore()   // se a rodada acabou no meio da foto, o teclado do usuário volta
        PhotoStore.cleanupLater(applicationContext, 20_000L)   // a última foto sai da galeria depois que o WhatsApp terminar com ela
    }

    fun setCheckApproval(checking: Boolean) {
        isCheckingApproval = checking
    }

    // --- Lógica interna ---

    private fun cancelAll() {
        timeoutRunnable?.let { handler.removeCallbacks(it) }
        checkRunnable?.let { handler.removeCallbacks(it) }
        typingRunnable?.let { handler.removeCallbacks(it) }
        timeoutRunnable = null
        checkRunnable = null
        typingRunnable = null
    }

    private fun scheduleCheck(delayMs: Long, attempt: Int) {
        checkRunnable?.let { handler.removeCallbacks(it) }
        checkRunnable = Runnable {
            if (isActive) tryActOnScreen(attempt)
        }
        handler.postDelayed(checkRunnable!!, delayMs)
    }

    private fun tryActOnScreen(attempt: Int) {
        if (!isActive) return

        try {
            val root = rootInActiveWindow
            if (root == null) {
                if (attempt < 5) scheduleCheck(2000L, attempt + 1)
                else safeFinish("retry_env")
                return
            }

            val pkg = root.packageName?.toString() ?: ""
            // só vale o WhatsApp ESCOLHIDO (normal ou Business): nunca age no outro
            if (!isTargetWhatsApp(pkg)) {
                safeRecycle(root)
                if (attempt < 5) scheduleCheck(2000L, attempt + 1)
                else safeFinish("retry_env")
                return
            }

            // WhatsApp com a conta banida ou sem cadastro: não adianta seguir errando grupo por grupo; pausa com o motivo
            val saude = WaHealth.classify(root)
            if (saude == WaHealth.BANNED || saude == WaHealth.NO_ACCOUNT) {
                safeRecycle(root)
                WaHealth.set(applicationContext, pkg, saude)
                RunRuntime.stopNote = WaHealth.pauseText(pkg, saude)
                RunLog.add(applicationContext, "⛔ " + RunRuntime.stopNote)
                safeFinish(if (saude == WaHealth.BANNED) "wa_banned" else "wa_noaccount")
                return
            }

            // mensagens: se o chat anterior pode ter ficado aberto, não escreve aqui (a mensagem podia ir para o grupo errado):
            // sai do WhatsApp e refaz este grupo do zero
            if (isSendingMessage && !RunRuntime.leftChatOk) {
                safeRecycle(root)
                RunLog.add(applicationContext, "⚠ O chat anterior pode ter ficado aberto: saio do WhatsApp e refaço este grupo")
                safeFinish("retry_env")
                return
            }

            val status = when {
                listOpts != null && isSendingMessage -> listAct(root, attempt)   // rodada pela lista: decide o que fazer nesta conversa
                isSendingMessage  -> trySendMessage(root)
                isCheckingApproval -> tryCheckApproval(root)
                else              -> tryJoinGroup(root)
            }
            safeRecycle(root)

            when (status) {
                "not_found" -> {
                    // a tela não mostrou nada conhecido: é FALHA (vai para o Retentar falhas do painel), não link inválido.
                    // Link inválido de verdade é reconhecido pelo texto do WhatsApp (tryJoinGroup).
                    if (attempt < 5) scheduleCheck(2000L, attempt + 1)
                    else {
                        // rodada pela lista: o Registro diz o que estava embaixo da conversa (para reconhecer da próxima vez)
                        if (listOpts != null && isSendingMessage) listLogUnknown()
                        safeFinish("error")
                    }
                }
                "typing" -> {
                    // Digitação humana em andamento: os passos agendados (scheduleTyping) terminam o fluxo
                }
                else -> leaveChat(status)
            }
        } catch (e: Exception) {
            // Qualquer crash — volta pro app com segurança
            safeFinish("retry_env")
        }
    }

    private fun safeFinish(status: String) {
        imeVoltaDoTexto()
        exitAndReturn(status)
    }

    // ---------------- Saída segura do WhatsApp e volta ao app ----------------
    // Antes: dois toques em Voltar "às cegas". Se o WhatsApp já tinha saído (ou nunca abriu), o Voltar caía no PRÓPRIO app e o fechava.
    // Agora: só aperta Voltar enquanto o WhatsApp escolhido estiver na frente, confere a cada passo e para assim que sair do chat.

    private class Front(val known: Boolean, val whatsapp: Boolean, val composer: Boolean)

    private fun readFront(): Front {
        val root: AccessibilityNodeInfo? = try { rootInActiveWindow } catch (e: Exception) { null }
        if (root == null) return Front(false, false, false)
        return try {
            val wa = isTargetRoot(root)
            val input = if (wa) findChatInput(root) else null
            val composer = input != null
            safeRecycle(input)
            Front(true, wa, composer)
        } catch (e: Exception) {
            Front(false, false, false)
        } finally {
            safeRecycle(root)
        }
    }

    private fun exitAndReturn(status: String) {
        isActive = false
        cancelAll()
        // rodada pela lista: sai só até a lista de conversas e a rodada segue dali, com o WhatsApp na frente
        val pelaLista = listOpts != null && isSendingMessage
        setStep(if (pelaLista) "voltando para a lista de conversas" else "saindo do WhatsApp")
        // um instante para o que acabou de ser tocado (Enviar, Entrar...) terminar antes de sair
        handler.postDelayed({ if (pelaLista) listExitStep(status, 0, 0) else exitStep(status, 0, 0) }, 800L)
    }

    private fun exitStep(status: String, backs: Int, unknown: Int) {
        val f = readFront()
        when {
            !f.known -> {
                // janela em transição: espera um pouco; se continuar sem ler, assume que o WhatsApp não está na frente
                if (unknown < 3) handler.postDelayed({ exitStep(status, backs, unknown + 1) }, 500L)
                else finishExit(status, true)
            }
            !f.whatsapp -> finishExit(status, true)                 // outro app na frente (o nosso ou a tela inicial): NÃO aperta Voltar
            !f.composer && backs >= 2 -> finishExit(status, true)   // já está fora do chat (2 toques: o 1º pode só ter fechado o teclado)
            backs >= 5 -> finishExit(status, false)                 // 5 toques e ainda está no chat
            else -> {
                if (draftToClear && f.composer) clearChatDraft()    // texto nosso que não saiu: não fica como rascunho no grupo
                try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (e: Exception) {}
                handler.postDelayed({ exitStep(status, backs + 1, 0) }, 900L)
            }
        }
    }

    private fun finishExit(status: String, left: Boolean) {
        RunRuntime.leftChatOk = left
        if (!left) RunLog.add(applicationContext, "⚠ Não consegui sair da conversa do WhatsApp (5 toques em Voltar). Volto ao app mesmo assim")
        // "arch" (comunidade para arquivar) só se resolve na lista de conversas: sem chegar nela, não arquivou = falha
        returnToApp(comFalhaStatus(status))
    }

    private fun returnToApp(status: String) {
        if (hasReturned) return
        hasReturned = true
        isActive = false
        setStep("voltando ao app")
        val seq = activeSeq
        // o resultado também vai dentro do Intent: se a tela do app tiver sido fechada pelo sistema,
        // a nova tela recebe o resultado e o processo continua
        bringAppToFront(1) { intent ->
            intent.putExtra(MainActivity.EXTRA_STATUS, status)
            intent.putExtra(MainActivity.EXTRA_SEQ, seq)
        }
        handler.postDelayed({
            hasReturned = false
            MainActivity.instance?.onGroupProcessed(status, seq)
        }, 600L)
    }

    // ---------------- Rodada pela lista: segue dentro do WhatsApp ----------------
    // Antes, a cada conversa o app saía do WhatsApp (2 toques em Voltar), vinha para a frente e abria o WhatsApp de novo, que
    // voltava com a lista no começo (descia a lista toda outra vez). Agora sai só até a LISTA de conversas (ela fica onde estava)
    // e entrega o resultado direto à tela do app, que fica atrás; a próxima conversa sai dali. O app só volta para a frente
    // quando a rodada para (fim, pausa) ou quando algo sai do esperado (aí do jeito de antes).

    private fun listExitStep(status: String, backs: Int, unknown: Int) {
        val root: AccessibilityNodeInfo? = try { rootInActiveWindow } catch (e: Exception) { null }
        if (root == null) {
            // janela em transição: espera um pouco; se continuar sem ler, volta ao app como antes
            if (unknown < 3) handler.postDelayed({ listExitStep(status, backs, unknown + 1) }, 500L)
            else finishExit(status, true)
            return
        }
        if (!isTargetRoot(root)) {
            safeRecycle(root)
            finishExit(status, true)   // outro app na frente (o nosso, a tela inicial): não aperta Voltar; volta ao app como antes
            return
        }
        var naLista = false
        var composer = false
        try {
            val input = findChatInput(root)
            composer = input != null
            safeRecycle(input)
            if (!composer && !listSelectionMode(root) && !estaNaConversa(root)) {
                val chats = listFindChats(root)
                // a tela da comunidade também tem uma lista (os grupos dela), com a seta de voltar no alto: ali ainda não é a
                // lista de conversas (ela não tem a seta)
                naLista = chats != null && chats.rows.isNotEmpty() && !comTemVoltar(root) && comTipoTela(root) != COM_TELA
                safeRecycle(chats?.node)
            }
        } catch (e: Exception) { }
        safeRecycle(root)
        when {
            naLista -> listReport(status)
            backs >= 5 -> finishExit(status, false)   // 5 toques e a lista não apareceu: volta ao app como antes
            else -> {
                if (draftToClear && composer) clearChatDraft()   // texto nosso que não saiu: não fica como rascunho na conversa
                try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (e: Exception) {}
                handler.postDelayed({ listExitStep(status, backs + 1, 0) }, 900L)
            }
        }
    }

    /** Chegou na lista de conversas: entrega o resultado direto à tela do app, sem trazer o app para a frente. */
    private fun listReport(status: String) {
        if (hasReturned) return
        // número que não está no WhatsApp: apaga a conversa (segurando a linha na lista) antes de entregar o resultado
        if (listApagarConversa) {
            listApagarConversa = false
            if (status == "del_chat" && listOpts?.test != true) {
                apagarStart()
                return
            }
        }
        // comunidade: se ela continuou na lista (erro do WhatsApp) ou se não deu para sair, arquiva antes de entregar o resultado
        if (listArquivar && listOpts?.test != true && status in setOf("left_community", "arch", "skip_other", "admin_only")) {
            listArquivar = false
            comArquivarStart(status)
            return
        }
        listArquivar = false
        val st = comFalhaStatus(status)
        RunRuntime.leftChatOk = true   // a lista de conversas está na tela: nenhuma conversa ficou aberta
        if (MainActivity.instance == null) {
            returnToApp(st)   // a tela do app foi fechada pelo sistema: volta ao app como antes (o resultado vai junto)
            return
        }
        hasReturned = true
        isActive = false
        setStep("na lista de conversas")
        val seq = activeSeq
        handler.postDelayed({
            hasReturned = false
            val act = MainActivity.instance
            if (act != null) act.onListChatDone(st, seq) else returnToApp(st)
        }, 300L)
    }

    /** A rodada pela lista parou com o WhatsApp na frente (fim, pausa): traz a tela do app de volta. */
    fun showApp() {
        bringAppToFront(1, null)
    }

    /** O WhatsApp escolhido está na frente agora? (rodada pela lista: a próxima conversa sai dali, sem abrir o WhatsApp de novo) */
    fun waNaFrente(pkg: String): Boolean {
        val root = try { rootInActiveWindow } catch (e: Exception) { null } ?: return false
        val ok = root.packageName?.toString() == pkg
        safeRecycle(root)
        return ok
    }

    /** No meio de uma conversa, procurando a próxima na lista ou entregando um resultado? */
    fun ocupado(): Boolean = isActive || listBusy || hasReturned

    private var lastFrontAlertAt = 0L

    /** Traz o app para a frente e CONFERE: se não apareceu, tenta de novo (até 3 vezes); no fim avisa com uma notificação para tocar. */
    private fun bringAppToFront(attempt: Int, extras: ((Intent) -> Unit)?) {
        try {
            val intent = packageManager.getLaunchIntentForPackage("com.groupjoiner")
            intent?.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent != null && attempt == 1 && extras != null) extras(intent)
            intent?.let { startActivity(it) }
        } catch (e: Exception) {}
        handler.postDelayed({
            if (MainActivity.isForeground) return@postDelayed
            if (attempt < 3) {
                bringAppToFront(attempt + 1, null)
            } else {
                RunLog.add(
                    applicationContext,
                    "⚠ O app não voltou para a frente sozinho (o celular pode estar bloqueando janelas em segundo plano: veja a aba Config)"
                )
                val agora = System.currentTimeMillis()
                if (agora - lastFrontAlertAt > 5 * 60_000L) {
                    lastFrontAlertAt = agora
                    ForegroundService.alert(
                        applicationContext, "On Groups ficou em segundo plano",
                        "O WhatsApp ficou na frente. Toque aqui para voltar ao app."
                    )
                }
            }
        }, 2000L)
    }

    // --- Fase 1: Entrar no grupo ---

    private fun tryJoinGroup(root: AccessibilityNodeInfo): String {
        return try {
            // Já é membro: o link abriu direto a CONVERSA do grupo (reenvio, ou grupo em que o celular já estava).
            // Vem ANTES de procurar o botão Entrar: dentro da conversa, uma mensagem com "entrar" ou "pedido" seria tocada por engano.
            if (estaNaConversa(root)) {
                if (!RunRuntime.leftChatOk) {
                    // pode ser a conversa do grupo ANTERIOR que ficou aberta: sai do WhatsApp e refaz este grupo do zero
                    RunLog.add(applicationContext, "⚠ O chat anterior pode ter ficado aberto: saio do WhatsApp e refaço este grupo")
                    return "retry_env"
                }
                RunLog.add(applicationContext, "👥 Já é membro: o link abriu a conversa do grupo")
                return "already_member"
            }
            // Já é membro (o WhatsApp avisa com uma frase; compara sem acento: "Você já é..." com acento nunca batia).
            // Só vale sem botão de convite na tela: a descrição de um grupo pode ter uma frase parecida
            if (telaDiz(root, frasesJaMembro) && !temBotaoConvite(root)) return "already_member"
            // Pedido já enviado
            for (t in listOf("cancelar pedido", "cancel request", "withdraw request")) {
                if (root.findAccessibilityNodeInfosByText(t).isNotEmpty()) return "pending"
            }
            // Link que não vale mais (redefinido, revogado, grupo apagado): INVÁLIDO de verdade (sai das listas do painel)
            if (telaDiz(root, frasesLinkInvalido)) {
                RunLog.add(applicationContext, "❌ O WhatsApp diz que o link de convite não vale mais")
                return "invalid"
            }
            // Entrar no grupo
            for (t in listOf("entrar no grupo", "join group", "entrar", "join")) {
                val nodes = root.findAccessibilityNodeInfosByText(t)
                for (node in nodes) {
                    if (tryClickNode(node)) { safeRecycle(node); return "joined" }
                    safeRecycle(node)
                }
            }
            // Enviar pedido
            for (t in listOf("enviar pedido", "send request", "solicitar", "request to join")) {
                val nodes = root.findAccessibilityNodeInfosByText(t)
                for (node in nodes) {
                    if (tryClickNode(node)) { safeRecycle(node); return "requested" }
                    safeRecycle(node)
                }
            }
            // Varredura ampla
            scanForJoinButton(root)
        } catch (e: Exception) {
            "not_found"
        }
    }

    // O que o WhatsApp escreve quando o link de convite não vale mais (sem acento e em minúsculas, como o norm() deixa)
    private val frasesLinkInvalido = listOf(
        "link de convite invalido", "link de convite nao e valido", "link de convite foi redefinido", "link de convite foi revogado",
        "link de convite expirou", "link foi redefinido", "link foi revogado", "convite foi redefinido", "convite expirou",
        "nao foi possivel entrar no grupo", "nao e possivel entrar no grupo", "nao foi possivel participar do grupo",
        "este grupo nao existe", "grupo nao existe mais",
        "invite link is invalid", "invite link was reset", "invite link was revoked", "invite link has expired",
        "couldn't join this group", "couldnt join this group", "can't join this group", "cant join this group",
        "this group no longer exists"
    )

    // O que o WhatsApp escreve quando o celular já está no grupo (sem acento e em minúsculas, como o norm() deixa)
    private val frasesJaMembro = listOf(
        "voce ja e membro", "voce ja e participante", "ja e participante deste grupo",
        "you're already a member", "you are already a member", "already a participant", "you're already in this group"
    )

    // Botões da tela de convite, comparados pelo rótulo INTEIRO (uma mensagem da conversa com "entrar" no meio não conta)
    private val botoesConvite = setOf(
        "entrar no grupo", "participar do grupo", "join group", "enviar pedido", "pedir para entrar", "solicitar entrada",
        "send request", "request to join"
    )

    /** A tela tem o botão Entrar no grupo / Enviar pedido? (= é a tela de convite, o celular ainda não está no grupo) */
    private fun temBotaoConvite(root: AccessibilityNodeInfo): Boolean {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 500) {
                val node = q.removeFirst()
                n++
                if (norm(node.text?.toString() ?: "").trim() in botoesConvite ||
                    norm(node.contentDescription?.toString() ?: "").trim() in botoesConvite
                ) return true
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
        return false
    }

    /**
     * A tela é a CONVERSA de um grupo (o celular já é membro)? O campo de digitar da conversa (id "entry", ligado) basta.
     * Os outros sinais (campo com a dica "Mensagem"/"Message", cabeçalho da conversa com ids "conversation_contact...",
     * campo de digitar desligado embaixo = grupo em que só os admins escrevem) só valem se a tela NÃO tiver botão de convite.
     */
    private fun estaNaConversa(root: AccessibilityNodeInfo): Boolean {
        var sinal = false
        val altura = resources.displayMetrics.heightPixels
        val b = Rect()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 500) {
                val node = q.removeFirst()
                n++
                val id = node.viewIdResourceName ?: ""
                if (id.endsWith("/entry") && node.isEnabled) return true
                if (id.endsWith("/conversation_contact") || id.endsWith("/conversation_contact_name") || id.endsWith("/conversation_contact_status")) {
                    sinal = true
                }
                if (id.endsWith("/entry") || node.className?.toString()?.contains("EditText") == true) {
                    node.getBoundsInScreen(b)
                    val dica = if (Build.VERSION.SDK_INT >= 26) (node.hintText?.toString() ?: "") else ""
                    val rotulo = norm((node.contentDescription?.toString() ?: "") + " " + dica)
                    if (rotulo.contains("mensagem") || rotulo.contains("message") || (!node.isEnabled && b.top > altura * 0.6)) sinal = true
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
        return sinal && !temBotaoConvite(root)
    }

    /** A tela atual tem algum destes textos? (compara sem acento e sem diferença de maiúsculas) */
    private fun telaDiz(root: AccessibilityNodeInfo, frases: List<String>): Boolean {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 300) {
                val node = q.removeFirst()
                n++
                val t = norm((node.text?.toString() ?: "") + " " + (node.contentDescription?.toString() ?: "")).replace('’', '\'')
                if (t.isNotBlank() && frases.any { t.contains(it) }) return true
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
        return false
    }

    private fun scanForJoinButton(root: AccessibilityNodeInfo): String {
        return try {
            val joinKw = listOf("entrar", "join", "participar")
            val requestKw = listOf("pedido", "request", "solicitar", "pedir")
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                val text = (node.text?.toString() ?: "").lowercase()
                val desc = (node.contentDescription?.toString() ?: "").lowercase()
                val combined = "$text $desc"
                if (node.isClickable && combined.isNotBlank()) {
                    when {
                        joinKw.any { combined.contains(it) } -> {
                            RunLog.add(applicationContext, "👆 Toque (varredura de entrada): ${describeNode(node)}")
                            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            queue.forEach { safeRecycle(it) }
                            return "joined"
                        }
                        requestKw.any { combined.contains(it) } -> {
                            RunLog.add(applicationContext, "👆 Toque (varredura de pedido): ${describeNode(node)}")
                            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            queue.forEach { safeRecycle(it) }
                            return "requested"
                        }
                    }
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it) }
                }
            }
            "not_found"
        } catch (e: Exception) {
            "not_found"
        }
    }

    // --- Fase 2: Enviar mensagem ---

    private fun trySendMessage(root: AccessibilityNodeInfo): String {
        return try {
            // Detectar se só admin pode enviar
            val adminTexts = listOf(
                "so administradores", "only admins", "apenas administradores",
                "admins can send", "somente administradores", "admin only",
                "so adm", "only administrators"
            )
            for (t in adminTexts) {
                if (root.findAccessibilityNodeInfosByText(t).isNotEmpty()) return "admin_only"
            }
            // Detectar campo desabilitado (campo existe mas nao é editável)
            // o campo de digitar de um CHAT (na parte de baixo da tela): nunca a barra de pesquisa do topo
            val inputNode = findChatInput(root)
            if (inputNode == null) {
                // Verifica se tem campo mas desabilitado
                val disabledInput = findDisabledInput(root)
                if (disabledInput != null) {
                    safeRecycle(disabledInput)
                    return "admin_only"
                }
                return "not_found"
            }
            if (messageToSend.isBlank()) {
                safeRecycle(inputNode)
                RunLog.add(applicationContext, "⚠ A mensagem programada está vazia: não enviei nada")
                return "error"
            }
            // Todo envio passa pelos mesmos passos conferidos (digita, confere o texto, toca em Enviar, confere que saiu).
            // Com a digitação humana desligada os passos são curtos e o texto vai de uma vez; antes esse caminho mandava sair do chat
            // enquanto ainda tocava em Enviar, e a mensagem podia ficar só como rascunho.
            safeRecycle(inputNode)
            // Com foto e texto na legenda: primeiro o texto no campo do chat (passos conferidos) e depois a foto, que leva o texto
            // junto como legenda. Com foto sem legenda (ou se a legenda não deu 2 vezes nesta rodada): primeiro a foto e depois o
            // texto. Sem foto (ou foto já enviada neste grupo): direto para o texto.
            val fotoAqui = photoPlanned && PhotoStore.supported() && !PhotoStore.alreadySent(photoKey())
            // sem o teclado do On Groups pronto a foto não sai: nem escreve o texto (a etapa da foto pausa com o motivo)
            val tecladoPronto = Build.VERSION.SDK_INT >= 30 && KeyboardBridge.isEnabled(applicationContext)
            textFirst = fotoAqui && captionMode && PhotoStore.captionFails < 2 && tecladoPronto
            if (fotoAqui && !textFirst) startImageStep() else startHumanTyping()
            return "typing"
        } catch (e: Exception) {
            "not_found"
        }
    }

    private val sendLabels = setOf("enviar", "send", "enviar mensagem", "send message")

    // O botão Enviar do chat: prefere o id "send"; senão o rótulo exato (Enviar/Send); só em último caso uma palavra parecida,
    // e só na metade de baixo da tela. Só vale botão visível, ligado e tocável.
    private fun findSendButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var byId: AccessibilityNodeInfo? = null
        var byLabel: AccessibilityNodeInfo? = null
        var byWord: AccessibilityNodeInfo? = null
        val altura = resources.displayMetrics.heightPixels
        val b = Rect()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var seen = 0
        while (q.isNotEmpty() && seen < 800) {
            val n = q.removeFirst()
            seen++
            if (n.isClickable && n.isEnabled && n.isVisibleToUser) {
                val id = n.viewIdResourceName ?: ""
                val cd = norm(n.contentDescription?.toString() ?: "").trim()
                val tx = norm(n.text?.toString() ?: "").trim()
                if (id.endsWith(":id/send")) {
                    if (byId == null) byId = n
                } else if (cd in sendLabels || tx in sendLabels) {
                    if (byLabel == null) byLabel = n
                } else if (cd.contains("enviar") || cd.contains("send") || tx.contains("enviar") || tx.contains("send")) {
                    n.getBoundsInScreen(b)
                    if (b.top > altura / 2 && byWord == null) byWord = n
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return byId ?: byLabel ?: byWord
    }

    private val knownLabels = setOf(
        "enviar", "send", "enviar mensagem", "send message", "entrar no grupo", "join group", "entrar", "join", "participar",
        "enviar pedido", "send request", "solicitar", "request to join", "cancelar pedido", "cancel request",
        "todos", "@todos", "mais opcoes", "more options"
    )

    private fun showLabel(s: String): String =
        if (s.isEmpty()) "" else if (norm(s).trim() in knownLabels) s else mask(s.take(20))

    // Descrição curta de um botão para o registro: rótulos conhecidos de botão aparecem; qualquer outro texto sai com letras trocadas por x
    private fun describeNode(n: AccessibilityNodeInfo?): String {
        if (n == null) return "-"
        val id = n.viewIdResourceName?.substringAfterLast('/') ?: "-"
        return "id=$id texto=${showLabel(n.text?.toString() ?: "")} desc=${showLabel(n.contentDescription?.toString() ?: "")}"
    }

    // --- Fase 2 (modo humano): passos agendados ---
    // Sequência por grupo: "lê" o grupo -> toca no campo -> escreve palavra por palavra -> relê -> envia -> fica um instante -> sai.
    // Cada passo busca a tela de novo (os nós antigos ficam inválidos) e confere que ainda é o WhatsApp.

    // Tempos de cada passo: com digitação humana valem os tempos "de gente"; sem ela (só quando há @todos) ficam curtos
    private fun dRead(): Long = if (humanTyping) HumanTyping.readPauseMs() else 400L
    private fun dFocus(): Long = if (humanTyping) HumanTyping.focusPauseMs() else 250L
    private fun dWord(word: String): Long = if (humanTyping) HumanTyping.wordDelayMs(word, typingWpm) else 60L
    private fun dBeforeSend(): Long = if (humanTyping) HumanTyping.beforeSendPauseMs() else 400L
    private fun dStay(): Long = if (humanTyping) HumanTyping.stayAfterSendMs() else 1_500L

    // Diz ao painel online o que o app está fazendo agora (o sinal sai logo, respeitando o intervalo mínimo)
    private fun setStep(text: String) {
        if (RunRuntime.step == text) return
        RunRuntime.step = text
        PanelClient.beat(applicationContext)
    }

    private fun startHumanTyping() {
        setStep("lendo o grupo")
        val words = HumanTyping.splitWords(messageToSend)
        mentionTried = false
        mentionInvolved = false
        draftToClear = true                    // até a mensagem sair, o que for escrito é apagado se o app sair do grupo
        expectedPlain = messageToSend.trim()   // o que o campo precisa ter na hora de enviar
        // O limite de 20 s do setWaiting() não serve para digitar: troca por um proporcional ao tamanho da mensagem
        timeoutRunnable?.let { handler.removeCallbacks(it) }
        val limit = Runnable { if (isActive) safeFinish("retry_env") }
        timeoutRunnable = limit
        handler.postDelayed(limit, 60_000L + words.size * 6_000L)
        scheduleTyping(dRead()) { typingFocus(words) }
    }

    private fun scheduleTyping(delayMs: Long, action: () -> Unit) {
        typingRunnable?.let { handler.removeCallbacks(it) }
        val step = Runnable {
            if (!isActive) return@Runnable
            try { action() } catch (e: Exception) { safeFinish("error") }
        }
        typingRunnable = step
        handler.postDelayed(step, delayMs)
    }

    // Acha o campo de mensagem na tela atual (só no WhatsApp) e roda [block] nele.
    private fun withInputField(block: (AccessibilityNodeInfo) -> Unit): Boolean {
        val root = rootInActiveWindow
        return try {
            val pkg = root?.packageName?.toString() ?: ""
            var input = if (root != null && isTargetWhatsApp(pkg)) findChatInput(root) else null
            // a lista de marcação (@todos) pode virar a "janela ativa": então o campo de digitar está em outra janela do WhatsApp
            if (input == null) input = findInputInOtherWindows()
            if (input == null) {
                false
            } else {
                try { block(input) } finally { safeRecycle(input) }
                true
            }
        } catch (e: Exception) {
            false
        } finally {
            safeRecycle(root)
        }
    }

    private fun findInputInOtherWindows(): AccessibilityNodeInfo? {
        return try {
            val todas = windows ?: return null
            for (w in todas) {
                val r = w.root ?: continue
                if (isTargetRoot(r)) {
                    val found = findChatInput(r)
                    if (found != null) return found
                }
            }
            null
        } catch (e: Exception) { null }
    }

    private fun setInputText(input: AccessibilityNodeInfo, text: String) {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun typingFocus(words: List<String>) {
        setStep("tocando no campo de mensagem")
        val ok = withInputField { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        if (!ok) {
            safeFinish("retry_env")
            return
        }
        scheduleTyping(dFocus() + dWord(words[0])) {
            typingWord(words, 0, "")
        }
    }

    // Mostra a palavra [index] (o tempo de "escrevê-la" já passou) e agenda a próxima
    private fun typingWord(words: List<String>, index: Int, typed: String) {
        // a primeira palavra @todos da mensagem vira marcação (as outras, se houver, ficam como texto)
        if (!mentionTried && isMentionWord(words[index])) {
            typingMention(words, index, typed)
            return
        }
        if (!humanTyping) {
            // sem digitação humana: escreve de uma vez tudo o que vem até a marcação @todos (ou até o fim)
            setStep("escrevendo a mensagem")
            var end = index
            val sb = StringBuilder(typed)
            while (end < words.size && !(!mentionTried && isMentionWord(words[end]))) {
                sb.append(words[end])
                end++
            }
            val all = sb.toString()
            val okAll = withInputField { setInputText(it, all) }
            if (!okAll) { clearDraftAndFinish(); return }
            if (end < words.size) scheduleTyping(dWord(words[end])) { typingMention(words, end, all) }
            else scheduleTyping(dBeforeSend()) { typingSend(1) }
            return
        }
        setStep("digitando a palavra ${index + 1} de ${words.size}")
        val text = typed + words[index]
        val ok = withInputField { setInputText(it, text) }
        if (!ok) { clearDraftAndFinish(); return }
        if (index + 1 < words.size) {
            scheduleTyping(dWord(words[index + 1])) { typingWord(words, index + 1, text) }
        } else {
            scheduleTyping(dBeforeSend()) { typingSend(1) }
        }
    }

    // ---------------- Envio conferido ----------------
    // 1) Antes de enviar: o campo tem EXATAMENTE a mensagem programada? Se não, reescreve (texto simples) e confere de novo.
    //    Nunca envia um texto diferente do programado: se não conseguir acertar, limpa o campo e não envia.
    // 2) Toca no botão Enviar certo. 3) Depois do toque: o campo esvaziou? Se a mensagem continua lá, toca de novo (até 3 vezes).

    private var expectedPlain = ""
    private var mentionInvolved = false

    private fun stripAll(s: String): String =
        s.filter { !it.isWhitespace() && it.code != 0x200B && it.code != 0x200E && it.code != 0x200F && it.code != 0xFEFF }

    // Espaços e quebras de linha não contam (o WhatsApp pode mudar); letras, números, emojis e a ordem contam.
    // Com marcação @todos o WhatsApp mostra a marcação do jeito dele: só confere o que vem antes e o que vem depois dela.
    private fun matchesExpected(curRaw: String): Boolean {
        val cur = stripAll(curRaw)
        if (cur.isEmpty()) return false
        val exp = stripAll(expectedPlain)
        if (!mentionInvolved) return cur == exp
        val m = Regex("@todos", RegexOption.IGNORE_CASE).find(exp) ?: return cur == exp
        val before = exp.substring(0, m.range.first)
        val after = exp.substring(m.range.last + 1)
        return cur.length >= before.length + after.length &&
            cur.startsWith(before, ignoreCase = true) && cur.endsWith(after, ignoreCase = true)
    }

    // Campo vazio mostra o texto de dica ("Mensagem"): isso não é mensagem digitada
    private fun showingHint(input: AccessibilityNodeInfo): Boolean = Build.VERSION.SDK_INT >= 26 && input.isShowingHintText

    private fun typingSend(attempt: Int) {
        imeVoltaDoTexto()   // a marcação tinha ligado o teclado do On Groups: o texto acabou, volta o do usuário
        setStep("conferindo o texto antes de enviar")
        var cur = ""
        var hint = false
        val found = withInputField { input ->
            cur = input.text?.toString() ?: ""
            hint = showingHint(input)
        }
        if (!found) { clearDraftAndFinish(); return }
        if (hint || !matchesExpected(cur)) {
            if (attempt >= 3) {
                RunLog.add(
                    applicationContext,
                    "⛔ O texto no campo não confere com a mensagem programada: NÃO enviei (campo limpo). " +
                        "Esperado ${stripAll(expectedPlain).length} caracteres, campo ${stripAll(cur).length}" +
                        (if (hint) " (campo mostrando a dica)" else "") +
                        ". Campo (letras trocadas por x): ${mask(cur.take(60))}"
                )
                clearDraftAndFinish()
                return
            }
            RunLog.add(applicationContext, "⚠ O texto no campo estava diferente do programado: reescrevi tudo (tentativa $attempt/3)")
            mentionInvolved = false
            val plain = expectedPlain
            withInputField { setInputText(it, plain) }
            scheduleTyping(600L) { typingSend(attempt + 1) }
            return
        }
        if (textFirst && !PhotoStore.alreadySent(photoKey())) {
            // texto na legenda: o texto está escrito e conferido no campo do chat; NÃO toca em Enviar: agora vem a foto, e o
            // WhatsApp leva este texto junto, como legenda (os passos da foto estão mais abaixo)
            RunLog.add(applicationContext, "📝 Texto escrito e conferido no campo: agora coloco a foto (o texto vai junto, como legenda)")
            startImageStep()
            return
        }
        typingSendClick(1)
    }

    private fun typingSendClick(n: Int) {
        setStep("tocando em Enviar")
        var botao: AccessibilityNodeInfo? = null
        var tocou = false
        val root = rootInActiveWindow
        if (root != null && isTargetRoot(root)) {
            botao = findSendButton(root)
            if (botao != null) tocou = botao.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        val descricao = describeNode(botao)
        safeRecycle(root)
        when {
            tocou -> {
                if (n == 1) {
                    markSentNow() // anota na hora: se algo cair depois, o app não manda de novo nesse grupo
                    RunLog.add(applicationContext, "👆 Toquei em Enviar ($descricao)")
                }
                scheduleTyping(1_100L) { typingSendCheck(n, 1) }
            }
            n < 3 -> scheduleTyping(900L) { typingSendClick(n + 1) }
            else -> {
                RunLog.add(applicationContext, "⛔ Não achei o botão Enviar (3 tentativas): NÃO enviei (campo limpo)")
                clearDraftAndFinish()
            }
        }
    }

    // Depois do toque em Enviar: o campo esvaziou? (esvaziou = a mensagem saiu)
    private fun typingSendCheck(n: Int, checks: Int) {
        setStep("conferindo que a mensagem saiu")
        var ainda = false
        val found = withInputField { input ->
            ainda = !showingHint(input) && matchesExpected(input.text?.toString() ?: "")
        }
        when {
            !found && checks < 2 -> scheduleTyping(700L) { typingSendCheck(n, checks + 1) }
            !found || !ainda -> {
                draftToClear = false   // a mensagem saiu: não há rascunho para apagar
                scheduleTyping(dStay()) { leaveChat("message_sent") }
            }
            n < 3 -> scheduleTyping(300L) { typingSendClick(n + 1) }   // a mensagem continua no campo: o toque não enviou
            else -> {
                try {
                    StorageManager.unmarkSent(
                        applicationContext, RunRuntime.currentLink ?: "", RunRuntime.currentPkg.ifEmpty { "com.whatsapp" }
                    )
                } catch (e: Exception) {}
                RunLog.add(applicationContext, "⛔ A mensagem continuou no campo depois de 3 toques em Enviar: NÃO saiu (campo limpo)")
                clearDraftAndFinish()
            }
        }
    }

    // Não conseguiu enviar (tela mudou / sem botão de enviar): apaga o que foi digitado para não deixar rascunho solto no grupo
    private fun clearDraftAndFinish() {
        try { withInputField { setInputText(it, "") } } catch (e: Exception) {}
        safeFinish("retry_env")   // draftToClear continua ligado: na saída o campo do chat é conferido de novo
    }

    // Saindo do grupo com texto nosso que não foi enviado (ex.: a foto falhou com o texto já escrito no campo): apaga o texto do
    // campo do CHAT (o de id "entry"; nunca a legenda da prévia nem outro campo). Chamado nos passos da saída, antes do Voltar;
    // com a prévia da foto ainda aberta o campo do chat não aparece e a limpeza fica para o passo seguinte.
    private fun clearChatDraft() {
        val root: AccessibilityNodeInfo? = try { rootInActiveWindow } catch (e: Exception) { null }
        try {
            if (root == null || !isTargetRoot(root)) return
            val entry = findEntryField(root) ?: return
            try {
                val sobrou = !showingHint(entry) && stripAll(entry.text?.toString() ?: "").isNotEmpty()
                if (sobrou) {
                    setInputText(entry, "")
                    entry.refresh()
                    val limpo = showingHint(entry) || stripAll(entry.text?.toString() ?: "").isEmpty()
                    RunLog.add(
                        applicationContext,
                        if (limpo) "🧹 Apaguei do campo do chat o texto que não foi enviado"
                        else "⚠ Não consegui apagar do campo do chat o texto que não foi enviado"
                    )
                }
                draftToClear = false
            } finally {
                safeRecycle(entry)
            }
        } catch (e: Exception) {
        } finally {
            safeRecycle(root)
        }
    }

    // O campo de digitar do chat, pelo id "entry" (só se for editável)
    private fun findEntryField(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var seen = 0
        while (q.isNotEmpty() && seen < 900) {
            val n = q.removeFirst()
            seen++
            if ((n.viewIdResourceName ?: "").endsWith("/entry") && n.isEditable) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return null
    }

    // ---------------- Texto como LEGENDA da foto (texto primeiro, foto depois) ----------------
    // 1) O texto é escrito no campo do chat com os passos conferidos de sempre (inclusive @todos), mas NÃO vai: o app não toca
    //    em Enviar. 2) A foto entra pelo teclado do On Groups; o WhatsApp abre a prévia levando o texto do campo para a legenda
    //    (e, ao enviar, tira o texto do campo do chat). 3) Na prévia o app lê a legenda (esperando uns segundos, porque o WhatsApp
    //    pode pôr o texto um instante depois de abrir a prévia): igual ao texto = segue; vazia ou sem campo = segue; diferente do
    //    texto (cortada, por exemplo) = apaga a legenda, porque nunca sai um texto diferente do programado. 4) Toca no Enviar da
    //    prévia e confere que voltou ao chat. 5) O texto só vai DE NOVO, separado, quando há certeza de que não foi na foto: a
    //    legenda foi apagada pelo app, ou o texto continua no campo do chat e não apareceu nem na legenda nem na mensagem nova do
    //    chat. Campo do chat vazio = o WhatsApp levou o texto para a legenda: pronto, sem repetir.

    // Depois da foto (prévia fechada, de volta ao chat): o que fazer com o texto
    private fun captionAfter(n: Int) {
        setStep("conferindo o texto depois da foto")
        var cur = ""
        var hint = false
        val found = withInputField { input ->
            cur = input.text?.toString() ?: ""
            hint = showingHint(input)
        }
        if (!found && n < 3) {
            scheduleTyping(700L) { captionAfter(n + 1) }
            return
        }
        val vazio = !found || hint || stripAll(cur).isEmpty()
        val igual = found && !hint && matchesExpected(cur)
        val rodizio = PhotoStore.modeText(applicationContext)
        // a legenda pode ter ido mesmo quando não deu para ler na prévia: confere a mensagem mais nova do chat
        val noChat = captionState != 1 && captionState != 3 && newestBubbleHasText()
        when {
            captionState == 3 -> {
                // a legenda foi apagada pelo app (não conferia com o texto): a foto foi sem o texto, então o texto vai agora
                if (igual) {
                    RunLog.add(applicationContext, "📷 Foto enviada sem legenda: mando o texto logo depois (rodízio $rodizio)")
                    armTextTimeout()
                    scheduleTyping(dBeforeSend()) { typingSend(1) }
                } else {
                    if (!vazio) withInputField { setInputText(it, "") }
                    RunLog.add(applicationContext, "📷 Foto enviada sem legenda: escrevo o texto de novo e mando logo depois (rodízio $rodizio)")
                    undoMentionCount()
                    scheduleTyping(jit(900L)) { startHumanTyping() }
                }
            }
            captionState == 1 || noChat -> {
                // o texto foi na legenda: tudo numa mensagem só. Se o WhatsApp deixou uma cópia no campo, apaga (não manda de novo)
                if (!vazio) withInputField { setInputText(it, "") }
                captionDone("📷 Foto enviada com o texto na legenda" + (if (captionState != 1) " (conferido no chat)" else "") + " (rodízio $rodizio)")
            }
            igual -> {
                // o texto continua no campo e não apareceu na legenda nem no chat: o WhatsApp não levou. Vai agora, logo depois da foto
                RunLog.add(applicationContext, "⚠ O WhatsApp não levou o texto para a legenda: mando o texto logo depois da foto (rodízio $rodizio)")
                armTextTimeout()
                scheduleTyping(dBeforeSend()) { typingSend(1) }
            }
            else -> {
                // o campo do chat esvaziou: o WhatsApp levou o texto para a legenda. Pronto, sem mandar de novo
                if (!vazio) withInputField { setInputText(it, "") }
                captionDone(
                    "📷 Foto enviada; o campo do chat esvaziou, então o texto foi junto na legenda (não mando de novo) (rodízio $rodizio)" +
                        (if (!found) ". Não consegui ler o campo do chat: confira no grupo" else "")
                )
            }
        }
    }

    // A mensagem mais nova do chat (a mais de baixo, logo acima do campo de digitar) começa com o texto programado? Serve para
    // saber se o texto foi na legenda da foto mesmo quando não deu para ler a legenda na prévia. Só olha textos, nunca campos.
    private fun newestBubbleHasText(): Boolean {
        val root: AccessibilityNodeInfo? = try { rootInActiveWindow } catch (e: Exception) { null }
        try {
            if (root == null || !isTargetRoot(root)) return false
            val exp = stripAll(expectedPlain)
            if (exp.length < 6) return false
            val k = minOf(40, exp.length)          // compara o começo (mensagem longa aparece cortada, com "Ler mais")
            val minimo = minOf(15, exp.length)     // ignora textos curtos (hora, "Ler mais", datas)
            val b = Rect()
            var limite = Int.MAX_VALUE             // topo do campo de digitar: a mensagem mais nova fica acima dele
            val campo = findEntryField(root)
            if (campo != null) {
                campo.getBoundsInScreen(b)
                limite = b.top
                safeRecycle(campo)
            }
            var maisBaixo = -1
            var bate = false
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(root)
            var seen = 0
            while (q.isNotEmpty() && seen < 1200) {
                val n = q.removeFirst()
                seen++
                val cls = n.className?.toString() ?: ""
                if (!n.isEditable && !cls.contains("EditText")) {
                    val st = stripAll(n.text?.toString() ?: "")
                    if (st.length >= minimo) {
                        n.getBoundsInScreen(b)
                        if (b.bottom <= limite + 4 && b.bottom > maisBaixo) {
                            maisBaixo = b.bottom
                            bate = st.length >= k && st.regionMatches(0, exp, 0, k)
                        }
                    }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
            return bate
        } catch (e: Exception) {
            return false
        } finally {
            safeRecycle(root)
        }
    }

    private fun captionDone(nota: String) {
        draftToClear = false
        RunLog.add(applicationContext, nota)
        setStep("foto com o texto na legenda enviada")
        scheduleTyping(dStay()) { leaveChat("message_sent") }
    }

    // A marcação @todos tentada no texto que não foi na foto não conta: ela vai ser tentada de novo quando o texto for reescrito
    private fun undoMentionCount() {
        if (!mentionTried) return
        RunRuntime.mentionTotal = (RunRuntime.mentionTotal - 1).coerceAtLeast(0)
        if (RunRuntime.mentionNote == "marcou @todos") RunRuntime.mentionOk = (RunRuntime.mentionOk - 1).coerceAtLeast(0)
        RunRuntime.mentionNote = ""
        mentionTried = false
    }

    // Limite de tempo para o texto que vai depois da foto (o da foto não serve mais: ele contaria como falha da foto)
    private fun armTextTimeout() {
        timeoutRunnable?.let { handler.removeCallbacks(it) }
        val limit = Runnable { if (isActive) safeFinish("retry_env") }
        timeoutRunnable = limit
        handler.postDelayed(limit, 60_000L)
    }

    // ---------------- Foto (pelo teclado do On Groups) ----------------
    // Com foto ligada, cada grupo recebe a foto no MESMO grupo que o app acabou de abrir:
    // toca na caixa de mensagem -> troca para o teclado do On Groups -> o teclado coloca a foto na caixa (como um GIF) ->
    // volta para o teclado do usuário -> o WhatsApp mostra a prévia -> toca em Enviar -> confere que voltou ao chat.
    // Sem legenda: a foto vai primeiro e o texto depois. Com o texto na legenda: o texto já foi escrito no campo ANTES da foto
    // e o WhatsApp leva esse texto para a legenda da prévia (veja "Texto como LEGENDA da foto" acima).
    // Nunca usa a galeria (não tem como pegar outra foto). Se algo não der certo, grava a tela no Registro (letras trocadas
    // por x) e: falha passageira = o grupo é refeito; falha que não muda sozinha (teclado desativado, WhatsApp que não aceita
    // foto pelo teclado) = pausa a rodada com o motivo; prévia que não apareceu = pausa para você conferir no grupo.
    // A foto só conta como enviada depois de conferida (assim um grupo refeito depois do texto não manda a foto de novo).

    private fun photoKey(): String = (RunRuntime.currentLink ?: "") + "|" + RunRuntime.currentPkg

    private val imgKnown = sendLabels + setOf(
        "legenda", "caption", "adicione uma legenda", "add a caption", "adicionar legenda", "adicionar uma legenda",
        "mensagem", "message", "emoji", "visualizacao unica", "view once", "voltar", "back", "navegar para cima", "navigate up",
        "cortar", "crop", "texto", "text", "desenhar", "draw", "figurinhas", "stickers", "hd", "qualidade", "quality",
        "girar", "rotate", "filtros", "filters", "descartar", "discard", "cancelar", "cancel", "ok"
    )

    private var imgStage = 2       // 2 = foto entregue (esperando a prévia); 3 = prévia (falta Enviar); 4 = enviada (conferindo)
    private var imgTicks = 0       // quantas olhadas já deu (limite geral)
    private var imgTries = 0       // tentativas sem avançar dentro da etapa atual
    private var imgSendClicks = 0  // toques no Enviar da prévia
    private var imgBackSeen = 0    // olhadas seguidas já de volta ao chat
    private var imgFile: java.io.File? = null
    private var imePrev = ""       // teclado do usuário antes da troca ("" = não trocamos)

    private fun jit(base: Long): Long = base + Random.nextLong(0L, 350L)

    private class ImgScan {
        var chatEntry = false                       // campo de mensagem do chat à vista
        var caption = false                         // campo de legenda da prévia da foto
        var send: AccessibilityNodeInfo? = null     // botão Enviar da prévia (nunca o do chat)
        var captionNode: AccessibilityNodeInfo? = null  // campo de digitar da prévia (a legenda), se apareceu
        var captionText: String? = null             // o que está escrito nele ("" = vazio; null = não achei o campo)
    }

    // Lê as janelas do WhatsApp: a prévia é uma tela (ou janela) SEM o campo do chat, com legenda e/ou botão Enviar
    private fun scanImageScreen(roots: List<AccessibilityNodeInfo>): ImgScan {
        val s = ImgScan()
        for (root in roots) {
            var rootEntry = false
            var rootCaption = false
            var rootSend: AccessibilityNodeInfo? = null
            var rootSendById = false
            var rootCapNode: AccessibilityNodeInfo? = null   // campo com id/dica de legenda
            var rootAnyNode: AccessibilityNodeInfo? = null   // senão, o primeiro campo de digitar à vista
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(root)
            var seen = 0
            while (q.isNotEmpty() && seen < 900) {
                val n = q.removeFirst()
                seen++
                val id = n.viewIdResourceName ?: ""
                val cls = n.className?.toString() ?: ""
                val tx = norm(n.text?.toString() ?: "").trim()
                val cd = norm(n.contentDescription?.toString() ?: "").trim()
                val dica = if (Build.VERSION.SDK_INT >= 26) norm(n.hintText?.toString() ?: "").trim() else ""
                if (id.endsWith("/entry")) rootEntry = true
                // campo de legenda da prévia: um campo de digitar (nunca o texto da legenda de uma foto no chat)
                if (cls.contains("EditText")) {
                    if (id.endsWith("/caption") || dica.contains("legenda") || dica.contains("caption") || cd.contains("legenda") || cd.contains("caption")) {
                        rootCaption = true
                        if (rootCapNode == null) rootCapNode = n
                    } else if (rootAnyNode == null && n.isVisibleToUser) {
                        rootAnyNode = n
                    }
                }
                if (n.isVisibleToUser && n.isEnabled && (id.endsWith(":id/send") || tx in sendLabels || cd in sendLabels)) {
                    val porId = id.endsWith(":id/send")
                    if (rootSend == null || (porId && !rootSendById)) {
                        rootSend = n
                        rootSendById = porId
                    }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
            if (rootEntry) {
                s.chatEntry = true
            } else {
                if (rootCaption) s.caption = true
                if (rootSend != null && s.send == null) s.send = rootSend
                val campo = rootCapNode ?: rootAnyNode
                if (campo != null && s.captionNode == null) {
                    s.captionNode = campo
                    s.captionText = captionTextOf(campo)
                }
            }
        }
        return s
    }

    private val captionHints = setOf("adicione uma legenda", "add a caption", "adicionar legenda", "adicionar uma legenda", "legenda", "caption")

    // O texto escrito na legenda. Campo vazio mostra a dica ("Adicione uma legenda..."): isso não é texto escrito
    private fun captionTextOf(campo: AccessibilityNodeInfo): String {
        val texto = campo.text?.toString() ?: ""
        if (Build.VERSION.SDK_INT >= 26 && campo.isShowingHintText) return ""
        val dica = if (Build.VERSION.SDK_INT >= 26) (campo.hintText?.toString() ?: "") else ""
        val t = norm(texto).trim().trimEnd('.', '…', ' ')
        if (dica.isNotEmpty() && t == norm(dica).trim().trimEnd('.', '…', ' ')) return ""
        if (t in captionHints) return ""
        return texto
    }

    private fun imgTap(n: AccessibilityNodeInfo, what: String): Boolean {
        val ok = clickWithAncestors(n)
        RunLog.add(applicationContext, "👆 Foto: toque em $what (${describeNode(n)})" + (if (ok) "" else " — sem resposta"))
        return ok
    }

    private fun startImageStep() {
        setStep("preparando a foto")
        imgStage = 2
        imgTicks = 0
        imgTries = 0
        imgSendClicks = 0
        imgBackSeen = 0
        captionState = -1   // texto na legenda: a legenda da prévia ainda não foi lida
        captionClears = 0
        captionLooks = 0
        armImgTimeout()
        scheduleTyping(400L) { imgPrepare() }
    }

    // O limite de 20 s do setWaiting() não serve: troca por um para a foto (o texto põe o dele depois)
    private fun armImgTimeout() {
        timeoutRunnable?.let { handler.removeCallbacks(it) }
        val limit = Runnable { if (isActive) imgFail("tempo esgotado (100 s)") }
        timeoutRunnable = limit
        handler.postDelayed(limit, 100_000L)
    }

    private fun imgPrepare() {
        try {
            val ctx = applicationContext
            if (Build.VERSION.SDK_INT < 30) {
                imgStop("a foto pelo teclado precisa de Android 11 ou mais novo")
                return
            }
            if (!KeyboardBridge.isEnabled(ctx)) {
                imgStop("o teclado do On Groups não está ativado (no app: aba Por lista > Ativar teclado)")
                return
            }
            val file = PhotoStore.pickFor(ctx, photoKey())
            if (file == null) {
                imgStop("não há foto guardada no app")
                return
            }
            imgFile = file
            imgKbdFocus(1)
        } catch (e: Exception) {
            imgFail("erro ao preparar a foto: " + (e.message ?: "?"))
        }
    }

    // Toca na caixa de mensagem do grupo e troca para o teclado do On Groups: ele entrega a foto assim que chega no campo
    private fun imgKbdFocus(attempt: Int) {
        setStep("abrindo o teclado do On Groups")
        val file = imgFile
        if (file == null) {
            imgFail("a foto da vez sumiu")
            return
        }
        val tocou = withInputField {
            it.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            it.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        if (!tocou) {
            if (attempt < 3) scheduleTyping(900L) { imgKbdFocus(attempt + 1) } else imgFail("não achei a caixa de mensagem do grupo")
            return
        }
        val ctx = applicationContext
        val nosso = KeyboardBridge.imeId(ctx)
        val atual = KeyboardBridge.currentIme(ctx)
        if (imePrev.isEmpty() && atual.isNotEmpty() && atual != nosso) imePrev = atual
        KeyboardBridge.result = null
        KeyboardBridge.pending = KeyboardBridge.Request(RunRuntime.currentPkg.ifEmpty { "com.whatsapp" }, file, System.currentTimeMillis())
        var trocou = false
        if (Build.VERSION.SDK_INT >= 30) {
            trocou = try { softKeyboardController.switchToInputMethod(nosso) } catch (e: Exception) { false }
        }
        if (!trocou) {
            KeyboardBridge.pending = null
            imgStop("o Android não deixou trocar para o teclado do On Groups")
            return
        }
        RunLog.add(ctx, "⌨ Foto: troquei para o teclado do On Groups")
        OnGroupsKeyboard.instance?.tryCommitPending()   // se o teclado já estava ligado no campo
        scheduleTyping(jit(900L)) { imgKbdWait(1) }
    }

    // Espera o teclado contar se o WhatsApp aceitou a foto
    private fun imgKbdWait(n: Int) {
        setStep("esperando o teclado entregar a foto")
        val r = KeyboardBridge.result
        if (r == null) {
            if (n == 3 || n == 6) OnGroupsKeyboard.instance?.tryCommitPending()
            if (n < 9) {
                scheduleTyping(700L) { imgKbdWait(n + 1) }
                return
            }
            KeyboardBridge.pending = null
            imgFail("o teclado do On Groups não chegou na caixa de mensagem")
            return
        }
        KeyboardBridge.result = null
        RunLog.add(
            applicationContext,
            "⌨ Foto: o campo de mensagem aceita: ${r.accepted} · ${r.note}" + (if (r.mime.isNotEmpty()) " (${r.mime})" else "")
        )
        imeRestore()
        if (!r.ok) {
            imgStop("o WhatsApp não aceitou a foto pelo teclado (${r.note}; aceita: ${r.accepted})")
            return
        }
        imgStage = 2
        imgTries = 0
        scheduleTyping(jit(1_600L)) { imgTick() }
    }

    // Volta para o teclado que o usuário usava antes da foto
    private fun imeRestore() {
        imeTexto = false
        KeyboardBridge.pendingText = null
        KeyboardBridge.holdUntil = 0L
        val prev = imePrev
        imePrev = ""
        if (prev.isEmpty() || Build.VERSION.SDK_INT < 30) return
        try { softKeyboardController.switchToInputMethod(prev) } catch (e: Exception) { }
    }

    private fun imgTick() {
        if (!isActive) return
        val roots = mentionRoots()
        try {
            imgTicks++
            if (imgTicks > 30) {
                imgFail("passos demais sem chegar ao fim")
                return
            }
            if (roots.isEmpty()) {
                imgTries++
                if (imgTries >= 5) imgFail("o WhatsApp saiu da frente") else scheduleTyping(1_200L) { imgTick() }
                return
            }
            val s = scanImageScreen(roots)
            val preview = s.caption || s.send != null
            when (imgStage) {
                2 -> {
                    setStep("esperando a prévia da foto")
                    if (preview) {
                        imgStage = 3
                        imgTries = 0
                        scheduleTyping(200L) { imgTick() }
                    } else {
                        imgTries++
                        if (imgTries >= 6) {
                            imgCheck("a prévia não apareceu depois de o teclado entregar a foto (o WhatsApp pode ter mandado direto ou ignorado)")
                        } else {
                            scheduleTyping(jit(1_000L)) { imgTick() }
                        }
                    }
                }
                3 -> {
                    // texto na legenda: antes do Enviar, confere a legenda que o WhatsApp montou com o texto do campo
                    if (textFirst && !captionCheck(s)) return
                    setStep(if (textFirst) "tocando em Enviar (foto com o texto na legenda)" else "tocando em Enviar (foto)")
                    val enviar = s.send
                    if (enviar != null && imgTap(enviar, if (textFirst) "Enviar a foto com o texto" else "Enviar a foto")) {
                        // texto na legenda: anota na hora, como no texto (se algo cair depois, o grupo não recebe tudo de novo)
                        if (textFirst && imgSendClicks == 0) markSentNow()
                        imgSendClicks++
                        imgStage = 4
                        imgTries = 0
                        imgBackSeen = 0
                        scheduleTyping(jit(1_800L)) { imgTick() }
                    } else {
                        imgTries++
                        if (imgTries >= 5) imgFail("não achei o botão Enviar da prévia da foto") else scheduleTyping(jit(900L)) { imgTick() }
                    }
                }
                else -> {
                    setStep("conferindo que a foto saiu")
                    val enviar = s.send
                    when {
                        preview -> {
                            // ainda na prévia: o toque pode não ter pegado
                            if (enviar != null && imgSendClicks < 3 && imgTap(enviar, "Enviar a foto (de novo)")) {
                                imgSendClicks++
                                scheduleTyping(jit(1_500L)) { imgTick() }
                            } else {
                                imgTries++
                                if (imgTries >= 4) {
                                    if (textFirst) unmarkSentNow()   // nada saiu: a nova tentativa do grupo não pode ser pulada
                                    imgFail("a foto não saiu (a prévia continua aberta)")
                                } else {
                                    scheduleTyping(jit(1_000L)) { imgTick() }
                                }
                            }
                        }
                        s.chatEntry -> {
                            imgBackSeen++
                            if (imgBackSeen >= 2) imgDone() else scheduleTyping(jit(900L)) { imgTick() }
                        }
                        else -> {
                            imgTries++
                            if (imgTries >= 8) imgFail("não voltei ao chat depois de enviar a foto") else scheduleTyping(jit(1_000L)) { imgTick() }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            imgFail("erro na foto: " + (e.message ?: "?"))
        } finally {
            roots.forEach { safeRecycle(it) }
        }
    }

    // Texto na legenda, na prévia, antes do Enviar: lê a legenda e devolve true para seguir (tocar em Enviar).
    // Igual ao texto = segue. Vazia ou sem campo à vista = segue (o texto deve ter ficado no campo do chat: é conferido depois).
    // Diferente do texto (cortada, por exemplo) = apaga a legenda e olha de novo, porque nunca sai um texto diferente do
    // programado; se não conseguir apagar, a foto não vai (o grupo é refeito e, até o fim da rodada, a foto vai antes do texto).
    private fun captionCheck(s: ImgScan): Boolean {
        if (captionState in 0..2) return true
        val leg = s.captionText
        val legTxt = leg ?: ""
        val vazia = stripAll(legTxt).isEmpty()
        if (captionState == 3) {
            // a legenda que não conferia foi apagada: só segue com ela vazia
            if (vazia) return true
            if (captionClears < 2) {
                captionClears++
                s.captionNode?.let { setInputText(it, "") }
                scheduleTyping(jit(900L)) { imgTick() }
                return false
            }
            PhotoStore.captionFails = 2
            RunLog.add(applicationContext, "⚠ Até o fim desta rodada a foto vai antes do texto (sem legenda)")
            imgFail("a legenda da prévia não confere com o texto e não consegui apagar")
            return false
        }
        // o WhatsApp pode pôr o texto na legenda um instante depois de abrir a prévia: vazia (ou sem campo) olha de novo antes de
        // decidir (até 4 olhadas a mais, ~3 s)
        if (vazia && captionLooks < 4) {
            captionLooks++
            setStep("esperando o texto aparecer na legenda")
            scheduleTyping(750L) { imgTick() }
            return false
        }
        return when {
            leg == null -> {
                captionState = 0
                RunLog.add(applicationContext, "📝 Foto: não achei a legenda na prévia; depois de enviar confiro se o texto foi junto")
                dumpImageScreen("legenda: campo não encontrado na prévia")
                true
            }
            vazia -> {
                captionState = 2
                RunLog.add(applicationContext, "📝 Foto: a prévia está sem legenda; depois de enviar confiro o campo do chat")
                dumpImageScreen("legenda: prévia sem o texto")
                true
            }
            matchesExpected(legTxt) -> {
                captionState = 1
                RunLog.add(applicationContext, "📝 Foto: a prévia já tem o texto na legenda (conferido)")
                true
            }
            else -> {
                captionState = 3
                captionClears = 1
                RunLog.add(
                    applicationContext,
                    "⚠ Foto: a legenda da prévia não confere com o texto (legenda ${stripAll(legTxt).length} caracteres, " +
                        "texto ${stripAll(expectedPlain).length}): apago a legenda; a foto vai sem ela e o texto logo depois"
                )
                dumpImageScreen("legenda: diferente do texto")
                s.captionNode?.let { setInputText(it, "") }
                scheduleTyping(jit(900L)) { imgTick() }
                false
            }
        }
    }

    private fun unmarkSentNow() {
        try {
            StorageManager.unmarkSent(applicationContext, RunRuntime.currentLink ?: "", RunRuntime.currentPkg.ifEmpty { "com.whatsapp" })
        } catch (e: Exception) {}
    }

    private fun imgDone() {
        val ctx = applicationContext
        PhotoStore.commitSent(ctx, photoKey())
        if (textFirst) {
            // texto na legenda: a foto saiu; agora confere se o texto foi junto (campo do chat vazio) ou ficou no campo
            textFirst = false
            armTextTimeout()
            setStep("foto enviada: conferindo o texto")
            scheduleTyping(jit(900L)) { captionAfter(1) }
            return
        }
        RunLog.add(ctx, "📷 Foto enviada neste grupo (rodízio ${PhotoStore.modeText(ctx)}). Agora o texto")
        setStep("foto enviada: indo para o texto")
        scheduleTyping(jit(1_500L)) { startHumanTyping() }
    }

    private fun imgCleanup() {
        KeyboardBridge.pending = null
        imeRestore()
    }

    // Falha passageira: nada de texto sem foto. Grava a tela no Registro (para calibrar), sai do WhatsApp e o grupo é refeito.
    private fun imgFail(reason: String) {
        imgCleanup()
        RunLog.add(applicationContext, "⛔ Foto: $reason. O texto NÃO foi enviado; o grupo será refeito")
        dumpImageScreen(reason)
        safeFinish("retry_env")
    }

    // Falha que não muda sozinha (teclado desativado, WhatsApp que não aceita foto pelo teclado): pausa a rodada com o motivo
    private fun imgStop(reason: String) {
        imgCleanup()
        RunRuntime.stopNote = "📷 Foto: $reason. Corrija e toque em Continuar (ou desligue a foto)"
        RunLog.add(applicationContext, "⛔ Foto: $reason. Nada foi enviado neste grupo; pausei a rodada")
        dumpImageScreen(reason)
        safeFinish("photo_stop")
    }

    // Não dá para saber se a foto saiu: pausa para o usuário conferir no grupo (nunca manda a foto duas vezes)
    private fun imgCheck(reason: String) {
        imgCleanup()
        if (textFirst) {
            // com o texto já escrito no campo a prévia não apareceu: até o fim da rodada a foto vai antes do texto (sem legenda)
            PhotoStore.captionFails = 2
            RunLog.add(applicationContext, "⚠ Até o fim desta rodada a foto vai antes do texto (sem legenda)")
        }
        RunRuntime.stopNote = "📷 Foto: $reason. Confira no grupo e toque em Continuar"
        RunLog.add(applicationContext, "⚠ Foto: $reason. Pausei para você conferir no grupo")
        dumpImageScreen(reason)
        safeFinish("photo_check")
    }

    // Nomes de botões e dicas do próprio WhatsApp ficam legíveis no diagnóstico (sem os "..." do fim); o resto vira x
    private fun imgKeep(s: String): String = if (norm(s).trim().trimEnd('.', '…', ' ') in imgKnown) s else mask(s.take(30))

    private fun winType(t: Int): String = when (t) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "app"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "teclado"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "sistema"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "acessibilidade"
        else -> "tipo $t"
    }

    // Estrutura da tela (sem nomes: letras viram x, só os nomes dos botões ficam legíveis). No máximo 6 por sessão.
    // Mostra também as janelas na tela (app, teclado, sistema) e, em cada campo, se é editável e a dica ("Adicione uma legenda").
    private fun dumpImageScreen(motivo: String) {
        if (PhotoStore.dumps >= 6) return
        PhotoStore.dumps++
        try {
            val sb = StringBuilder("🔍 Diagnóstico da foto ($motivo). Letras trocadas por x; só os nomes dos botões ficam legíveis")
            try {
                val todas = windows
                if (todas != null && todas.isNotEmpty()) {
                    val partes = todas.mapIndexed { i, w ->
                        val p = try { w.root?.packageName?.toString() ?: "?" } catch (e: Exception) { "?" }
                        "${i + 1}) ${winType(w.type)} $p" + (if (w.isActive) " (ativa)" else "") + (if (w.isFocused) " (foco)" else "")
                    }
                    sb.append("\n   janelas: ").append(partes.joinToString(" · "))
                }
            } catch (e: Exception) { }
            val janelas = mutableListOf<AccessibilityNodeInfo>()
            try { rootInActiveWindow?.let { janelas.add(it) } } catch (e: Exception) { }
            for (r in mentionRoots()) if (janelas.none { it == r }) janelas.add(r)
            val b = Rect()
            for ((wi, root) in janelas.withIndex()) {
                sb.append("\n   [janela ${wi + 1}] pacote ${root.packageName ?: "?"} | classe | id | texto | descrição | dica | estado | topo-fundo")
                var n = 0
                val q = ArrayDeque<AccessibilityNodeInfo>()
                q.add(root)
                while (q.isNotEmpty() && n < 70) {
                    val node = q.removeFirst()
                    val txt = node.text?.toString() ?: ""
                    val desc = node.contentDescription?.toString() ?: ""
                    val dica = if (Build.VERSION.SDK_INT >= 26) (node.hintText?.toString() ?: "") else ""
                    val clsFull = node.className?.toString() ?: ""
                    val campo = node.isEditable || clsFull.contains("EditText")
                    if (txt.isNotEmpty() || desc.isNotEmpty() || dica.isNotEmpty() || node.isClickable || campo) {
                        node.getBoundsInScreen(b)
                        val cls = clsFull.substringAfterLast('.').ifEmpty { "-" }
                        val id = node.viewIdResourceName?.substringAfterLast('/') ?: "-"
                        val estado = listOfNotNull(
                            if (node.isClickable) "toque" else null,
                            if (node.isEditable) "editável" else null,
                            if (node.isFocused) "foco" else null,
                            if (!node.isVisibleToUser) "oculto" else null,
                            if (!node.isEnabled) "desligado" else null
                        ).joinToString("+").ifEmpty { "-" }
                        sb.append("\n   $cls | $id | ${imgKeep(txt)} | ${imgKeep(desc)} | ${imgKeep(dica)} | $estado | ${b.top}-${b.bottom}")
                        n++
                    }
                    for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
                }
            }
            RunLog.add(applicationContext, sb.toString())
        } catch (e: Exception) { }
    }

    // ---------------- Verificar WhatsApp (comando do painel) ----------------
    // Abre cada WhatsApp instalado, olha a tela (conta banida? sem cadastro? funcionando?), vai para a tela inicial e, no fim,
    // traz o app de volta. Só leitura: não toca em nada dentro do WhatsApp.

    private var waCheckQueue = mutableListOf<String>()
    private val waCheckResult = LinkedHashMap<String, String>()
    private var waCheckDone: ((Map<String, String>) -> Unit)? = null

    fun checkWhatsApps(pkgs: List<String>, done: (Map<String, String>) -> Unit) {
        waCheckQueue = pkgs.toMutableList()
        waCheckResult.clear()
        waCheckDone = done
        RunRuntime.step = "verificando os WhatsApp"
        waCheckNext()
    }

    private fun waCheckNext() {
        if (waCheckQueue.isEmpty()) {
            relaunchApp(false)
            val cb = waCheckDone
            waCheckDone = null
            val res = LinkedHashMap(waCheckResult)
            handler.postDelayed({ cb?.invoke(res) }, 1_500L)
            return
        }
        val pkg = waCheckQueue.removeAt(0)
        if (!WaHealth.installed(applicationContext, pkg)) {
            waCheckResult[pkg] = WaHealth.NOT_INSTALLED
            WaHealth.set(applicationContext, pkg, WaHealth.NOT_INSTALLED)
            waCheckNext()
            return
        }
        val abriu = try {
            val i = packageManager.getLaunchIntentForPackage(pkg)
            if (i == null) {
                false
            } else {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
                true
            }
        } catch (e: Exception) {
            false
        }
        if (!abriu) {
            waCheckResult[pkg] = WaHealth.UNKNOWN
            waCheckNext()
            return
        }
        handler.postDelayed({ waCheckRead(pkg, 1) }, 3_500L)
    }

    private fun waCheckRead(pkg: String, attempt: Int) {
        val root: AccessibilityNodeInfo? = try { rootInActiveWindow } catch (e: Exception) { null }
        if (root == null || root.packageName?.toString() != pkg) {
            safeRecycle(root)
            if (attempt < 3) {
                handler.postDelayed({ waCheckRead(pkg, attempt + 1) }, 1_500L)
                return
            }
            waCheckResult[pkg] = WaHealth.UNKNOWN
            WaHealth.set(applicationContext, pkg, WaHealth.UNKNOWN)
            waCheckNext()
            return
        }
        val st = WaHealth.classify(root) ?: WaHealth.OK
        safeRecycle(root)
        waCheckResult[pkg] = st
        WaHealth.set(applicationContext, pkg, st)
        try { performGlobalAction(GLOBAL_ACTION_HOME) } catch (e: Exception) { }
        handler.postDelayed({ waCheckNext() }, 1_200L)
    }

    // ---------------- Marcação @todos (fase 2) ----------------
    // Quando a mensagem tem a palavra @todos SOZINHA (com espaço antes e depois, ou no começo/fim), o app escreve só o "@" no fim
    // do que já escreveu, espera o WhatsApp abrir a lista de marcação (nos grupos que têm, a opção "Todos" aparece junto com os
    // contatos) e toca em "Todos". Sem a opção, tira o "@" e envia o resto da mensagem (o motivo vai para o Registro).
    // O "@" precisa chegar ao campo como uma TECLA: até o 1.0.81 o app trocava o texto inteiro do campo (letra por letra até
    // "@todos") e a lista de marcação nunca abriu, em nenhum grupo. Agora: 1º cola o "@" no fim do campo; se a lista não abrir,
    // 2º o teclado do On Groups escreve o "@" (como um teclado de verdade; é o mesmo teclado da foto e precisa estar ativado).
    // O jeito que abriu a lista vai primeiro nos grupos seguintes.
    // Depois da marcação o campo guarda um pedaço "especial": reescrever o texto inteiro apagaria a marcação. Por isso as palavras
    // que vêm DEPOIS dela entram no fim do campo do mesmo jeito que o "@" entrou (colando ou pelo teclado), sem reescrever tudo.

    private val mentionLabels = setOf("todos", "@todos", "everyone", "@everyone", "all", "@all")
    private var mentionTried = false
    private var mentionTouched = false
    private var mentionVia = 0                    // como o resto da mensagem entra depois da marcação: 1 = colando; 2 = pelo teclado
    private var mentionBoa = 0                    // o jeito que abriu a lista de marcação por último (vai primeiro no grupo seguinte)
    private val mentionTentou = HashSet<Int>()    // jeitos já tentados neste grupo
    private val mentionPor = ArrayList<String>()  // o que aconteceu em cada jeito (vira o motivo, se não marcar)
    private var mentionSnap: Set<String> = emptySet()   // o que já estava na tela antes do "@" (não é a lista de marcação)
    private var imeTexto = false                  // o teclado do On Groups foi ligado para escrever a marcação (volta no fim do texto)

    // Ids das mensagens, do topo da conversa e do campo: nunca são a opção Todos (nem quando a mensagem de alguém diz "Todos")
    private val mentionIdsFora = setOf(
        "message_text", "caption", "date", "conversation_row_date_divider", "name_in_group", "name_in_group_tv",
        "conversation_contact_name", "conversation_contact_status", "entry"
    )

    private fun isMentionWord(piece: String): Boolean = piece.trim().equals("@todos", ignoreCase = true)

    private fun mentionKbdOk(): Boolean = Build.VERSION.SDK_INT >= 30 && KeyboardBridge.isEnabled(applicationContext)

    private fun mentionViaNome(via: Int): String = if (via == 2) "pelo teclado do On Groups" else "colando"

    private fun typingMention(words: List<String>, index: Int, typed: String) {
        mentionTried = true
        mentionTouched = false
        mentionTentou.clear()
        mentionPor.clear()
        RunRuntime.mentionTotal++
        mentionAt(words, index, typed, if (mentionBoa == 2 && mentionKbdOk()) 2 else 1)
    }

    // Escreve só o "@" no fim do que já foi escrito, do jeito [via] (1 = colando; 2 = pelo teclado do On Groups)
    private fun mentionAt(words: List<String>, index: Int, typed: String, via: Int) {
        setStep("escrevendo o @ da marcação")
        mentionTentou.add(via)
        // o "@" só abre a lista no começo do campo ou depois de um espaço; o campo fica só com o que já foi escrito (cursor no fim)
        val base = if (typed.isNotEmpty() && !typed.last().isWhitespace()) "$typed " else typed
        if (!withInputField { setInputText(it, base) }) { clearDraftAndFinish(); return }
        mentionSnap = mentionSnapshot()
        if (via == 2) {
            mentionKbdStart(words, index, typed)
            return
        }
        if (!withInputField { pasteAtEnd(it, "@") }) { clearDraftAndFinish(); return }
        scheduleTyping(1_200L) { mentionLook(words, index, typed, 1, 1) }
    }

    // 2º jeito: troca para o teclado do On Groups e ele escreve o "@" no campo, como uma tecla
    private fun mentionKbdStart(words: List<String>, index: Int, typed: String) {
        setStep("abrindo o teclado do On Groups para o @")
        withInputField {
            it.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            it.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        val ctx = applicationContext
        val nosso = KeyboardBridge.imeId(ctx)
        val atual = KeyboardBridge.currentIme(ctx)
        if (imePrev.isEmpty() && atual.isNotEmpty() && atual != nosso) imePrev = atual
        KeyboardBridge.textResult = null
        KeyboardBridge.holdUntil = System.currentTimeMillis() + 180_000L
        KeyboardBridge.pendingText = KeyboardBridge.TextRequest(RunRuntime.currentPkg.ifEmpty { "com.whatsapp" }, "@", System.currentTimeMillis())
        var trocou = atual == nosso
        if (Build.VERSION.SDK_INT >= 30) {
            if (!trocou) trocou = try { softKeyboardController.switchToInputMethod(nosso) } catch (e: Exception) { false }
        }
        if (!trocou) {
            KeyboardBridge.pendingText = null
            KeyboardBridge.holdUntil = 0L
            mentionNext(words, index, typed, 2, "o Android não deixou trocar de teclado")
            return
        }
        imeTexto = true
        OnGroupsKeyboard.instance?.tryCommitPending()   // se o teclado já estava ligado no campo
        scheduleTyping(900L) { mentionKbdWait(words, index, typed, 1) }
    }

    // Espera o teclado contar se escreveu o "@"
    private fun mentionKbdWait(words: List<String>, index: Int, typed: String, n: Int) {
        setStep("esperando o teclado do On Groups escrever o @")
        val r = KeyboardBridge.textResult
        if (r == null) {
            if (n == 3 || n == 6) OnGroupsKeyboard.instance?.tryCommitPending()
            if (n < 9) {
                scheduleTyping(700L) { mentionKbdWait(words, index, typed, n + 1) }
                return
            }
            KeyboardBridge.pendingText = null
            mentionNext(words, index, typed, 2, "o teclado não chegou no campo")
            return
        }
        KeyboardBridge.textResult = null
        if (!r.ok) {
            mentionNext(words, index, typed, 2, "o WhatsApp recusou o @ do teclado")
            return
        }
        scheduleTyping(1_000L) { mentionLook(words, index, typed, 2, 1) }
    }

    // Depois do "@": procura a opção Todos só no que apareceu depois dele (a lista de marcação) e toca nela
    private fun mentionLook(words: List<String>, index: Int, typed: String, via: Int, n: Int) {
        setStep("esperando a opção Todos aparecer")
        val roots = mentionRoots()
        val option = mentionFind(roots)
        if (option != null) {
            setStep("tocando na opção Todos")
            val tocou = clickWithAncestors(option)
            if (tocou) mentionTouched = true
            RunLog.add(
                applicationContext,
                "👆 Toquei na opção Todos (${describeNode(option)}; o @ entrou ${mentionViaNome(via)}): " + (if (tocou) "tocou" else "não deu para tocar")
            )
            scheduleTyping(800L) { mentionAfterTap(words, index, typed, via, 1) }
            return
        }
        var cur = ""
        var hint = false
        if (!withInputField { cur = it.text?.toString() ?: ""; hint = showingHint(it) }) { clearDraftAndFinish(); return }
        val entrou = !hint && stripAll(cur).endsWith("@")
        if (entrou && n < 4) {
            scheduleTyping(700L) { mentionLook(words, index, typed, via, n + 1) }
            return
        }
        val novos = mentionNovos(roots)
        val abriu = entrou && novos.isNotEmpty()
        if (abriu) mentionBoa = via   // a lista abriu: este jeito funciona (o grupo é que não tem a opção Todos)
        val why = when {
            !entrou -> "o @ não entrou no campo"
            novos.isEmpty() -> "a lista de marcação não abriu"
            else -> "a lista abriu sem a opção Todos (${novos.size} itens: " + novos.take(2).joinToString(", ") { maskKeep(it).take(14) } + ")"
        }
        mentionNext(words, index, typed, via, why, abriu)
    }

    // Este jeito não marcou: se a lista nem abriu, tenta o outro jeito; senão desiste (tira o "@" e segue com o resto da mensagem)
    private fun mentionNext(words: List<String>, index: Int, typed: String, via: Int, why: String, abriu: Boolean = false) {
        mentionPor.add(mentionViaNome(via) + ": " + why)
        val outro = if (via == 1) 2 else 1
        if (!abriu && outro !in mentionTentou && (outro == 1 || mentionKbdOk())) {
            if (via == 2) imeVoltaDoTexto()
            scheduleTyping(700L) { mentionAt(words, index, typed, outro) }
            return
        }
        if (!abriu && outro == 2 && outro !in mentionTentou) {
            mentionPor.add(if (Build.VERSION.SDK_INT < 30) "o teclado do On Groups precisa de Android 11" else "teclado do On Groups desativado")
        }
        typingMentionGiveUp(words, index, typed, mentionPor.joinToString("; ").take(150), mentionRoots())
    }

    // Depois do toque em Todos: a lista fechou e o "@" virou a marcação?
    private fun mentionAfterTap(words: List<String>, index: Int, typed: String, via: Int, n: Int) {
        val roots = mentionRoots()
        val option = mentionFind(roots)
        var cur = ""
        if (!withInputField { cur = it.text?.toString() ?: "" }) { clearDraftAndFinish(); return }
        if (option == null && !stripAll(cur).endsWith("@")) {
            mentionBoa = via
            mentionVia = via
            RunLog.add(applicationContext, "🏷 Marquei @todos (o @ entrou ${mentionViaNome(via)}; o resto da mensagem vai do mesmo jeito)")
            typingMentionDone(words, index)
            return
        }
        if (n >= 4) {
            val why = if (option != null) "toquei em Todos e a lista não fechou" else "toquei em Todos e a marcação não entrou"
            typingMentionGiveUp(words, index, typed, why, roots)
            return
        }
        if (option != null && n == 2) {
            val tocou = clickWithAncestors(option)
            RunLog.add(applicationContext, "👆 Toquei de novo na opção Todos (a lista continuou aberta): " + (if (tocou) "tocou" else "não deu para tocar"))
        }
        scheduleTyping(700L) { mentionAfterTap(words, index, typed, via, n + 1) }
    }

    // O teclado do On Groups foi ligado para a marcação: volta ao teclado do usuário (o texto acabou ou o jeito mudou)
    private fun imeVoltaDoTexto() {
        if (imeTexto) imeRestore()
    }

    // A marcação entrou: segue com o resto da mensagem (colando) ou, se era a última palavra, vai para o envio
    private fun typingMentionDone(words: List<String>, index: Int) {
        RunRuntime.mentionNote = "marcou @todos"
        mentionInvolved = true   // o WhatsApp mostra a marcação do jeito dele: a conferência olha só o que vem antes e depois
        RunRuntime.mentionOk++
        val next = index + 1
        if (next < words.size) {
            // a quebra de linha que vinha depois do @todos não sobrevive à marcação: devolve na primeira palavra seguinte
            val nl = words[index].substring(words[index].trimEnd().length).filter { it == '\n' }
            val w2 = if (nl.isEmpty()) words else words.toMutableList().also { it[next] = nl + it[next] }
            scheduleTyping(dWord(w2[next])) { typingPaste(w2, next) }
        } else {
            scheduleTyping(dBeforeSend()) { typingSend(1) }
        }
    }

    // Não deu para marcar: tira o "@" do campo e segue com o resto da mensagem sem o @todos (a quebra de linha que vinha depois dele fica)
    private fun typingMentionGiveUp(words: List<String>, index: Int, typed: String, why: String, roots: List<AccessibilityNodeInfo>) {
        RunRuntime.mentionNote = "sem marcar @todos ($why)"
        dumpMentionScreen(roots)
        imeVoltaDoTexto()
        mentionVia = 0
        // a mensagem esperada passa a ser a original SEM o @todos
        expectedPlain = words.filterIndexed { i, _ -> i != index }.joinToString("").trim()
        mentionInvolved = false
        val temQuebra = words[index].substring(words[index].trimEnd().length).contains('\n')
        val seguir = if (temQuebra) typed + "\n" else typed
        withInputField { setInputText(it, typed) }
        val next = index + 1
        when {
            next < words.size -> scheduleTyping(dWord(words[next])) { typingWord(words, next, seguir) }
            typed.isBlank() -> {
                RunLog.add(applicationContext, "⚠ a mensagem só tinha @todos e a marcação não foi possível: nada para enviar")
                safeFinish("error")
            }
            else -> scheduleTyping(dBeforeSend()) { typingSend(1) }
        }
    }

    // Depois da marcação: põe a próxima palavra no fim do campo (reescrever o texto inteiro apagaria a marcação)
    private fun typingPaste(words: List<String>, index: Int) {
        setStep("escrevendo o resto da mensagem")
        val piece = words[index]
        var before = ""
        var glue = ""
        var pasted = false
        val ok = withInputField { input ->
            before = input.text?.toString() ?: ""
            glue = if (before.isNotEmpty() && !before.last().isWhitespace() && !piece.first().isWhitespace()) " " else ""
            pasted = appendKeepingMention(input, glue + piece)
        }
        if (!ok) { clearDraftAndFinish(); return }
        scheduleTyping(350L) { typingPasteCheck(words, index, before, glue, pasted) }
    }

    // Escreve [text] no fim do campo sem apagar a marcação, do mesmo jeito que o "@" entrou: colando ou pelo teclado do On Groups
    private fun appendKeepingMention(input: AccessibilityNodeInfo, text: String): Boolean {
        if (mentionVia != 2) return pasteAtEnd(input, text)
        val kb = OnGroupsKeyboard.instance ?: return false
        KeyboardBridge.textResult = null
        KeyboardBridge.holdUntil = System.currentTimeMillis() + 180_000L
        KeyboardBridge.pendingText = KeyboardBridge.TextRequest(RunRuntime.currentPkg.ifEmpty { "com.whatsapp" }, text, System.currentTimeMillis())
        kb.tryCommitPending()
        val r = KeyboardBridge.textResult
        KeyboardBridge.pendingText = null
        KeyboardBridge.textResult = null
        return r?.ok == true
    }

    // Põe [text] na área de transferência e manda o campo colar (o cursor fica no fim depois da marcação)
    private fun pasteAtEnd(input: AccessibilityNodeInfo, text: String): Boolean {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("On Groups", text))
            input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            input.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (e: Exception) { false }
    }

    // Confere se a palavra colada apareceu no fim do campo. Se não, escreve o texto todo de uma vez:
    // a marcação vira texto simples, mas a mensagem sai completa (melhor do que sair faltando pedaço).
    private fun typingPasteCheck(words: List<String>, index: Int, before: String, glue: String, pasted: Boolean) {
        val piece = words[index]
        val ok = withInputField { input ->
            val now = input.text?.toString() ?: ""
            val entrou = pasted && now.length > before.length && now.trimEnd().endsWith(piece.trimEnd())
            if (!entrou) {
                setInputText(input, before + glue + piece)
                mentionInvolved = true
                RunRuntime.mentionNote = "⚠ @todos virou texto simples (não consegui escrever o resto da mensagem " + mentionViaNome(mentionVia) + ")"
            }
        }
        if (!ok) { clearDraftAndFinish(); return }
        val next = index + 1
        if (next < words.size) scheduleTyping(dWord(words[next])) { typingPaste(words, next) }
        else scheduleTyping(dBeforeSend()) { typingSend(1) }
    }

    // Janelas do WhatsApp a olhar: a tela ativa e, se o Android listar, janelas extras (a lista de marcação pode ser flutuante)
    private fun mentionRoots(): List<AccessibilityNodeInfo> {
        val list = mutableListOf<AccessibilityNodeInfo>()
        try {
            val ativa = rootInActiveWindow
            if (ativa != null && isTargetRoot(ativa)) list.add(ativa)
        } catch (e: Exception) {}
        try {
            val todas = windows
            if (todas != null) {
                for (w in todas) {
                    val r = w.root
                    if (r != null && isTargetRoot(r) && list.none { it == r }) list.add(r)
                }
            }
        } catch (e: Exception) {}
        return list
    }

    // Acha a opção "Todos" da lista de marcação: só entre o que apareceu depois do "@" (nunca uma mensagem do grupo, o nome do grupo
    // nem o campo de digitar). Havendo mais de uma, a mais baixa (perto do campo).
    private fun mentionFind(roots: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        var exact: AccessibilityNodeInfo? = null
        var exactTop = Int.MIN_VALUE
        var loose: AccessibilityNodeInfo? = null
        var looseTop = Int.MIN_VALUE
        val r = Rect()
        for (root in roots) {
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(root)
            var seen = 0
            while (q.isNotEmpty() && seen < 700) {
                val n = q.removeFirst()
                seen++
                if (mentionCandidate(n)) {
                    val t = norm(n.text?.toString() ?: "").trim()
                    val d = norm(n.contentDescription?.toString() ?: "").trim()
                    if (t in mentionLabels || d in mentionLabels) {
                        n.getBoundsInScreen(r)
                        if (r.top > exactTop) { exact = n; exactTop = r.top }
                    } else if (mentionLoose(t) || mentionLoose(d)) {
                        n.getBoundsInScreen(r)
                        if (r.top > looseTop) { loose = n; looseTop = r.top }
                    }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
        }
        return exact ?: loose
    }

    // Pode ser item da lista de marcação: visível, com texto, não é campo de digitar nem mensagem/topo da conversa, e não estava
    // na tela antes do "@"
    private fun mentionCandidate(n: AccessibilityNodeInfo): Boolean {
        if (!n.isVisibleToUser || n.isEditable) return false
        if ((n.className?.toString() ?: "").contains("EditText")) return false
        val id = n.viewIdResourceName?.substringAfterLast('/') ?: ""
        if (id in mentionIdsFora || id.startsWith("quoted")) return false
        if ((n.text?.toString() ?: "").isBlank() && (n.contentDescription?.toString() ?: "").isBlank()) return false
        return mentionKey(n) !in mentionSnap
    }

    // "Todos (32)", "Todos · notificar", "Mencionar todos", "Todos os participantes"... (nunca um contato "Todos Unidos")
    private val reTodos = Regex("^@?(todos|everyone)\\s*([(\\-–•·:,|]|$)")

    private fun mentionLoose(s: String): Boolean =
        s.length in 1..60 && (reTodos.containsMatchIn(s) || s.startsWith("mencionar todos") || s.startsWith("marcar todos") ||
            s.startsWith("notificar todos") || s.contains("todos os participantes") || s.contains("todos os membros") ||
            s.contains("todos do grupo"))

    private fun mentionKey(n: AccessibilityNodeInfo): String =
        (n.viewIdResourceName?.substringAfterLast('/') ?: "") + "|" + norm(n.text?.toString() ?: "").trim() + "|" +
            norm(n.contentDescription?.toString() ?: "").trim()

    // Tudo o que tem texto na tela do WhatsApp agora (antes do "@")
    private fun mentionSnapshot(): Set<String> {
        val out = HashSet<String>()
        for (root in mentionRoots()) {
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(root)
            var seen = 0
            while (q.isNotEmpty() && seen < 900) {
                val n = q.removeFirst()
                seen++
                if ((n.text?.toString() ?: "").isNotBlank() || (n.contentDescription?.toString() ?: "").isNotBlank()) out.add(mentionKey(n))
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
        }
        return out
    }

    // O que apareceu na tela depois do "@" (a lista de marcação, se abriu)
    private fun mentionNovos(roots: List<AccessibilityNodeInfo>): List<String> {
        val out = ArrayList<String>()
        for (root in roots) {
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(root)
            var seen = 0
            while (q.isNotEmpty() && seen < 700) {
                val n = q.removeFirst()
                seen++
                if (mentionCandidate(n)) out.add((n.text?.toString() ?: "").ifBlank { n.contentDescription?.toString() ?: "" })
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
        }
        return out
    }

    // Toca no nó ou, se ele não for clicável, no primeiro "pai" clicável (a linha inteira da lista)
    private fun clickWithAncestors(node: AccessibilityNodeInfo): Boolean {
        return try {
            var cur: AccessibilityNodeInfo? = node
            var level = 0
            while (cur != null && level < 6) {
                if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                cur = cur.parent
                level++
            }
            false
        } catch (e: Exception) { false }
    }

    private fun maskKeep(s: String): String {
        val t = norm(s).trim()
        return if (t in mentionLabels || mentionLoose(t)) s.take(40) else mask(s.take(30))
    }

    // Quando a marcação falha, grava no registro a estrutura da tela (sem nomes: letras viram x) para eu calibrar a busca. Máx. 3 por sessão.
    private fun dumpMentionScreen(roots: List<AccessibilityNodeInfo>) {
        if (RunRuntime.mentionDumps >= 3) return
        RunRuntime.mentionDumps++
        try {
            val sb = StringBuilder("🔍 Diagnóstico da marcação @todos (letras trocadas por x; só \"Todos\" fica legível)")
            var n = 0
            val b = Rect()
            for ((wi, root) in roots.withIndex()) {
                sb.append("\n   [janela ${wi + 1}] classe | id | texto | descrição | toque | topo-fundo")
                val q = ArrayDeque<AccessibilityNodeInfo>()
                q.add(root)
                while (q.isNotEmpty() && n < 70) {
                    val node = q.removeFirst()
                    val txt = node.text?.toString() ?: ""
                    val desc = node.contentDescription?.toString() ?: ""
                    if (txt.isNotEmpty() || desc.isNotEmpty() || node.isClickable) {
                        node.getBoundsInScreen(b)
                        val cls = node.className?.toString()?.substringAfterLast('.') ?: "-"
                        val id = node.viewIdResourceName?.substringAfterLast('/') ?: "-"
                        sb.append("\n   $cls | $id | ${maskKeep(txt)} | ${maskKeep(desc)} | ${if (node.isClickable) "toque" else "-"} | ${b.top}-${b.bottom}")
                        n++
                    }
                    for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
                }
            }
            RunLog.add(applicationContext, sb.toString())
        } catch (e: Exception) {}
    }

    // Falha sem causa clara: se o WhatsApp não está na frente, o problema é do ambiente (tela/WhatsApp), não do link
    private fun failureStatus(): String {
        return try {
            val root = rootInActiveWindow
            val pkg = root?.packageName?.toString() ?: ""
            safeRecycle(root)
            if (pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b") "error" else "retry_env"
        } catch (e: Exception) { "retry_env" }
    }

    // Chamado pelo vigia: traz o app para a frente e manda ele retomar o processo
    fun relaunchApp(recover: Boolean) {
        try {
            val intent = packageManager.getLaunchIntentForPackage("com.groupjoiner")
            intent?.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NEW_TASK)
            if (recover) intent?.putExtra(MainActivity.EXTRA_RECOVER, true)
            intent?.let { startActivity(it) }
        } catch (e: Exception) {}
    }

    // Painel online: traz o app para a frente para cumprir um comando (a tela do app é quem conduz o processo)
    fun relaunchForRemote() {
        try {
            val intent = packageManager.getLaunchIntentForPackage("com.groupjoiner")
            intent?.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NEW_TASK)
            intent?.putExtra(MainActivity.EXTRA_REMOTE, true)
            intent?.let { startActivity(it) }
        } catch (e: Exception) {}
    }

    // Cancela o que estiver em andamento (grupo atual: timers e digitação; escaneamento) e apaga rascunho, se houver
    fun abortCurrent() {
        isActive = false
        cancelAll()
        // derruba também tudo o que já estava agendado (voltar, devolver o resultado, passos do escaneamento):
        // nada do processo finalizado pode disparar depois e atrapalhar o próximo
        handler.removeCallbacksAndMessages(null)
        scanning = false
        scanRunnable = null
        scanTimeout = null
        scanPkg = ""
        listBusy = false        // busca na lista (rodada pela lista) também para
        listRunnable = null
        listTimeout = null
        hasReturned = false
        waCheckQueue.clear()
        waCheckDone = null
        KeyboardBridge.pending = null
        imeRestore()   // se parou no meio da foto, o teclado do usuário volta
        try { withInputField { setInputText(it, "") } } catch (e: Exception) {}   // apaga o texto que estava sendo escrito
        textFirst = false
        draftToClear = false
    }

    // ---------------- Escanear: lê a lista de conversas do WhatsApp (SÓ LEITURA: não envia nada) ----------------
    // Passos: acha a lista de conversas -> liga o filtro "Grupos" -> lê as linhas rolando a lista -> volta o filtro
    // para "Todas" -> salva o resultado e traz o app para a frente.

    private var scanning = false
    private var scanRunnable: Runnable? = null
    private var scanTimeout: Runnable? = null
    private val scanRows = LinkedHashMap<String, ScanRow>()
    private val scanNotes = mutableListOf<String>()
    private var scanDiag = ""
    private var scanPkg = ""
    private var scanPass = 0
    private var scanNoNew = 0
    private var scanChipClicked = false

    private class NodeInfo(val cls: String, val id: String, val text: String, val desc: String, val clickable: Boolean)

    private val timeLike = Regex("""^(\d{1,2}[:h]\d{2}|\d{1,2}/\d{1,2}(/\d{2,4})?|ontem|hoje|yesterday|today|seg|ter|qua|qui|sex|sab|dom|mon|tue|wed|thu|fri|sat|sun)\.?$""")
    private val onlyDigits = Regex("""\d{1,4}\+?""")
    private val unreadRe1 = Regex("""(\d+)\s+(?:mensagens?|messages?)\s+(?:nao\s+lidas?|unread)""")
    private val unreadRe2 = Regex("""(\d+)\s+unread""")

    fun startScan(pkg: String) {
        if (scanning) return
        scanPkg = pkg
        isActive = false
        cancelAll()
        scanning = true
        scanRows.clear()
        scanNotes.clear()
        scanDiag = ""
        scanPass = 0
        scanNoNew = 0
        scanChipClicked = false
        scanTimeout?.let { handler.removeCallbacks(it) }
        val t = Runnable {
            if (scanning) {
                scanNotes.add("tempo esgotado (3 min)")
                finishScan()
            }
        }
        scanTimeout = t
        handler.postDelayed(t, 180_000L)
        scheduleScan(3_000L) { scanPrepare(1) }
    }

    private fun scheduleScan(delayMs: Long, action: () -> Unit) {
        scanRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            if (!scanning) return@Runnable
            try {
                action()
            } catch (e: Exception) {
                scanNotes.add("erro: ${e.message}")
                finishScan()
            }
        }
        scanRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun isWhatsAppRoot(root: AccessibilityNodeInfo): Boolean {
        val pkg = root.packageName?.toString() ?: ""
        if (scanPkg.isNotEmpty()) return pkg == scanPkg // durante o escaneamento só vale o WhatsApp escolhido
        return pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b"
    }

    private fun norm(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

    private fun mask(s: String): String =
        s.map { if (it.isLetter()) 'x' else if (it.isDigit()) '9' else it }.joinToString("")

    private fun maskDesc(s: String): String {
        val t = norm(s)
        return if (unreadRe1.containsMatchIn(t) || unreadRe2.containsMatchIn(t) || t.contains("nao lida")) s else mask(s)
    }

    /** Garante que a lista de conversas está na tela: sai de um chat com BACK (no máximo 2 vezes) e reabre o WhatsApp se ele saiu. */
    private fun scanPrepare(attempt: Int) {
        val root = rootInActiveWindow
        if (root == null || !isWhatsAppRoot(root)) {
            safeRecycle(root)
            if (attempt >= 8) {
                scanNotes.add("o WhatsApp não abriu na frente")
                finishScan()
                return
            }
            if (attempt == 3 || attempt == 6) {
                try {
                    val i = packageManager.getLaunchIntentForPackage(scanPkg)
                        ?: Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(scanPkg)
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(i)
                } catch (e: Exception) {}
            }
            scheduleScan(1_500L) { scanPrepare(attempt + 1) }
            return
        }
        val composer = findComposer(root)
        safeRecycle(composer)
        safeRecycle(root)
        if (composer != null) {
            if (attempt <= 2) {
                scanNotes.add("estava dentro de uma conversa: voltei para a lista")
                performGlobalAction(GLOBAL_ACTION_BACK)
                scheduleScan(1_400L) { scanPrepare(attempt + 1) }
            } else {
                scanNotes.add("não consegui sair da conversa: abra a lista de Conversas no WhatsApp e tente de novo")
                finishScan()
            }
            return
        }
        scanChip()
    }

    /** Campo de digitar mensagem de um chat (a lista de conversas não tem). */
    private fun findComposer(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        while (q.isNotEmpty()) {
            val n = q.removeFirst()
            if (n.isEditable && (n.className?.toString() ?: "").contains("EditText")) {
                val dica = if (Build.VERSION.SDK_INT >= 26) (n.hintText?.toString() ?: "") else ""
                val t = norm((n.text?.toString() ?: "") + " " + (n.contentDescription?.toString() ?: "") + " " + dica)
                if (t.contains("mensagem") || t.contains("message")) return n
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return null
    }

    /**
     * A lista principal da tela: o RecyclerView/ListView com mais itens entre os que APARECEM na tela. O WhatsApp deixa as
     * listas das outras abas carregadas fora da tela; elas só valem se nenhuma lista aparecer.
     */
    private fun findListNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestVis: AccessibilityNodeInfo? = null
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        while (q.isNotEmpty()) {
            val n = q.removeFirst()
            val cls = n.className?.toString() ?: ""
            if (cls.contains("RecyclerView") || cls.contains("ListView")) {
                if (n.childCount > (best?.childCount ?: -1)) best = n
                if (n.isVisibleToUser && n.childCount > (bestVis?.childCount ?: -1)) bestVis = n
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return bestVis ?: best
    }

    /** Botão de filtro (chip) pelo texto; não procura dentro da lista de conversas. */
    private fun findChip(root: AccessibilityNodeInfo, nomes: List<String>): AccessibilityNodeInfo? {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        while (q.isNotEmpty()) {
            val n = q.removeFirst()
            val cls = n.className?.toString() ?: ""
            if (cls.contains("RecyclerView") || cls.contains("ListView")) continue
            val t = norm((n.text?.toString() ?: "").trim())
            val d = norm((n.contentDescription?.toString() ?: "").trim())
            if ((t in nomes || d in nomes) && (n.isClickable || n.parent?.isClickable == true)) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return null
    }

    private fun scanChip() {
        val root = rootInActiveWindow
        if (root == null) {
            scanNotes.add("sem janela do WhatsApp")
            finishScan()
            return
        }
        val chip = findChip(root, listOf("grupos", "groups"))
        if (chip != null) {
            val ok = tryClickNode(chip)
            scanChipClicked = ok
            scanNotes.add(if (ok) "filtro Grupos ligado" else "achei o filtro Grupos mas não consegui tocar nele")
        } else {
            scanNotes.add("filtro Grupos NÃO encontrado: li todas as conversas (podem entrar contatos pessoais)")
        }
        safeRecycle(root)
        scheduleScan(1_600L) { scanToTop(0) }
    }

    /** Antes de ler, rola a lista até o TOPO (ela pode estar no meio): assim o escaneamento cobre todos os grupos, de cima até embaixo. */
    private fun scanToTop(n: Int) {
        val root = rootInActiveWindow
        if (root == null || !isWhatsAppRoot(root)) {
            safeRecycle(root)
            scanNotes.add("saí do WhatsApp ao subir a lista")
            finishScan()
            return
        }
        val list = findListNode(root)
        val moveu = list?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) ?: false
        safeRecycle(list)
        safeRecycle(root)
        if (moveu && n < 60) {
            scheduleScan(350L) { scanToTop(n + 1) }
        } else {
            if (n > 0) scanNotes.add("subi a lista até o topo ($n rolagens)")
            scheduleScan(700L) { scanRead() }
        }
    }

    private fun flatten(node: AccessibilityNodeInfo, depth: Int, out: MutableList<NodeInfo>) {
        if (depth > 7 || out.size >= 60) return
        out.add(
            NodeInfo(
                node.className?.toString() ?: "",
                node.viewIdResourceName ?: "",
                node.text?.toString() ?: "",
                node.contentDescription?.toString() ?: "",
                node.isClickable
            )
        )
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            flatten(c, depth + 1, out)
            safeRecycle(c)
        }
    }

    /** Transforma uma linha da lista em (nome, não lidas). Devolve null se não parece uma conversa. */
    private fun parseRow(infos: List<NodeInfo>): ScanRow? {
        val textos = infos.filter { it.text.isNotBlank() }
        if (textos.size < 2) return null
        val porId = infos.firstOrNull { it.text.isNotBlank() && (it.id.contains("contact_name") || it.id.endsWith("/name")) }
        val candidato = porId ?: textos.firstOrNull {
            val t = norm(it.text.trim())
            !timeLike.matches(t) && !t.matches(onlyDigits)
        }
        val nome = candidato?.text?.trim() ?: return null
        if (norm(nome) == "arquivadas" || norm(nome) == "archived") return null

        var unread = 0
        var approx = false
        var achou = false
        for (n in infos) {
            for (s in listOf(n.desc, n.text)) {
                if (s.isBlank()) continue
                val t = norm(s)
                val m = unreadRe1.find(t) ?: unreadRe2.find(t)
                if (m != null) {
                    unread = m.groupValues[1].toIntOrNull() ?: 0
                    achou = true
                    break
                }
            }
            if (achou) break
        }
        if (!achou) {
            val c = infos.firstOrNull { it.text.matches(onlyDigits) && (it.id.contains("count") || it.id.contains("unread")) }
            if (c != null) {
                unread = c.text.filter { it.isDigit() }.toIntOrNull() ?: 0
                achou = true
            }
        }
        if (!achou && infos.any { norm(it.desc).contains("nao lida") }) {
            unread = 1
            approx = true
        }
        return ScanRow(nome, unread, approx)
    }

    private fun scanRead() {
        scanPass++
        val root = rootInActiveWindow
        if (root == null || !isWhatsAppRoot(root)) {
            safeRecycle(root)
            scanNotes.add("saí do WhatsApp durante a leitura")
            finishScan()
            return
        }
        val list = findListNode(root)
        if (list == null) {
            scanNotes.add("lista de conversas não reconhecida na tela")
            scanDiag = buildDiag(root, null)
            safeRecycle(root)
            finishScan()
            return
        }
        var added = 0
        val diagRows = mutableListOf<List<NodeInfo>>()
        for (i in 0 until list.childCount) {
            val row = list.getChild(i) ?: continue
            val infos = mutableListOf<NodeInfo>()
            flatten(row, 0, infos)
            safeRecycle(row)
            val parsed = parseRow(infos) ?: continue
            if (diagRows.size < 2) diagRows.add(infos)
            val old = scanRows[parsed.name]
            if (old == null) {
                scanRows[parsed.name] = parsed
                added++
            } else if (parsed.unread > old.unread) {
                scanRows[parsed.name] = parsed
            }
        }
        if (scanPass == 1) scanDiag = buildDiag(root, diagRows)
        if (added == 0) scanNoNew++ else scanNoNew = 0
        val podeRolar = list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        safeRecycle(list)
        safeRecycle(root)
        if (scanNoNew >= 2 || !podeRolar || scanPass >= 80) {
            scheduleScan(300L) { scanRestoreChip() }
        } else {
            scheduleScan(900L) { scanRead() }
        }
    }

    /** Devolve o filtro do WhatsApp para "Todas" (se o app tinha ligado "Grupos"). */
    private fun scanRestoreChip() {
        if (scanChipClicked) {
            val root = rootInActiveWindow
            if (root != null && isWhatsAppRoot(root)) {
                val chip = findChip(root, listOf("todas", "all"))
                if (chip != null) tryClickNode(chip)
            }
            safeRecycle(root)
        }
        scheduleScan(800L) { finishScan() }
    }

    /** Diagnóstico para calibrar a leitura: estrutura da tela e de 2 linhas, com letras trocadas por x e números por 9. */
    private fun buildDiag(root: AccessibilityNodeInfo, rows: List<List<NodeInfo>>?): String {
        val sb = StringBuilder()
        sb.append("Diagnóstico (letras trocadas por x e números por 9)\n")
        sb.append("--- tela (classe | id | filhos | rolável)\n")
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var cont = 0
        while (q.isNotEmpty() && cont < 40) {
            val n = q.removeFirst()
            cont++
            sb.append("${n.className} | ${n.viewIdResourceName ?: "-"} | ${n.childCount} | ${n.isScrollable}\n")
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        rows?.forEachIndexed { idx, infos ->
            sb.append("--- linha ${idx + 1} (classe | id | texto | descrição | toque)\n")
            infos.forEach {
                sb.append("${it.cls} | ${it.id.ifEmpty { "-" }} | ${mask(it.text)} | ${maskDesc(it.desc)} | ${it.clickable}\n")
            }
        }
        return sb.toString()
    }

    private fun finishScan() {
        if (!scanning) return
        scanning = false
        scanRunnable?.let { handler.removeCallbacks(it) }
        scanRunnable = null
        scanTimeout?.let { handler.removeCallbacks(it) }
        scanTimeout = null
        val rows = scanRows.values.toList()
        val nota = scanNotes.joinToString("; ")
        try { ScanStore.save(applicationContext, scanPkg, ScanResult(rows, nota, scanDiag, System.currentTimeMillis())) } catch (e: Exception) {}
        scanPkg = ""
        RunLog.add(applicationContext, "🔍 Escaneamento concluído: ${rows.size} conversas lidas" + (if (nota.isNotEmpty()) " ($nota)" else ""))
        // traz o app para a frente e confere que ele apareceu (senão tenta de novo e avisa)
        bringAppToFront(1) { intent -> intent.putExtra(MainActivity.EXTRA_SCAN_DONE, true) }
    }

    private fun markSentNow() {
        val link = RunRuntime.currentLink ?: return
        val pkg = RunRuntime.currentPkg.ifEmpty { "com.whatsapp" }
        try { StorageManager.markSent(applicationContext, link, pkg) } catch (e: Exception) {}
        // rodada pela lista: a pessoa que recebeu a pergunta não recebe de novo (anota na hora em que sai)
        if (listOpts != null && listKind == "person" && listCurName.isNotEmpty()) {
            try { StorageManager.markAsked(applicationContext, pkg, listCurName) } catch (e: Exception) {}
        }
    }

    // Sai do chat com segurança (só aperta Voltar com o WhatsApp na frente, conferindo), volta ao app e informa o resultado
    private fun leaveChat(status: String) {
        // rodada pela lista: a mensagem que saiu numa conversa com PESSOA é a pergunta
        val st = if (listOpts != null && listKind == "person" && status == "message_sent") "asked" else status
        exitAndReturn(st)
    }

    // ---------------- Rodada PELA LISTA de conversas (painel, feat 10) ----------------
    // O app abre o WhatsApp, desce a lista de conversas até o fim e entra na ÚLTIMA conversa que ainda não viu nesta rodada.
    // Lá dentro decide: grupo em que dá para escrever -> a mensagem; grupo em que só admin escreve (ou de que já saiu) -> sai e
    // apaga; comunidade -> sai da comunidade; pessoa -> a pergunta (uma vez só por pessoa). Para quando a última conversa que
    // falta é mais nova que a data de corte (N dias antes de hoje, fixada no começo; N = 2 para nas de ontem). No modo teste só
    // entra, olha e diz o que faria (não escreve, não sai, não apaga).
    // A busca na lista é daqui; o resto (cada conversa, pausa, retomada, painel) é o mesmo caminho dos grupos por link.

    private var listOpts: ListaOpts? = null
    private var listRunnable: Runnable? = null
    private var listTimeout: Runnable? = null
    private var listBusy = false            // procurando a próxima conversa na lista
    private var listSeq = 0L                // qual pedido da tela do app esta busca atende
    private var listPkg = ""
    private var listDone: Set<String> = emptySet()
    private var listUps = 0                 // rolagens para cima (as conversas de baixo já foram vistas nesta rodada)
    private var listUnknownDate = ""        // uma data que não consegui ler (exemplo para o aviso)
    private var listUnknownDiag = ""
    private var listCurName = ""            // nome da conversa aberta agora (como estava na lista)
    private var listSub = ""                // subtítulo do topo da conversa ("online", "Ana, Bruno, Você"...)
    private var listKind = ""               // o que a conversa aberta é: group, community, person, broadcast
    private var listScrolls = 0             // quantas vezes a lista desceu nesta busca
    private var listStill = 0               // tentativas seguidas em que a lista não desceu (o WhatsApp pode estar carregando mais)
    private var listBottomKey = ""          // a conversa mais de baixo na tentativa anterior (para saber se a lista andou)
    private var listProgressAt = 0L         // última vez que avisei a tela do app de que a descida está andando (vigia)
    private var listFirst = false           // 1ª conversa da rodada: escreve no Registro como foi a descida
    private var listTabNote = ""            // o que achei da aba Conversas (vai para o Registro)
    private var listChipNote = ""           // o que achei do filtro Todas (vai para o Registro)
    private var listTabTapped = false
    private var listRedo = 0                // 1ª conversa: quantas vezes desci a lista de novo (parou sem mostrar o fim)
    private var listTopNoted = false        // já avisei nesta rodada que a lista tinha voltado para o começo
    private var listSoApagar = false        // grupo de que já tinha saído: só exclui (o resultado é "Excluiu o grupo")
    private val listDeleteBounds = Rect()   // onde estava o botão de excluir da conversa (a confirmação é OUTRO botão)
    private var listTopo = ""               // o nome que estava no topo da conversa aberta (para o Registro)
    private var listAvisos = false          // a conversa tocada é a "Avisos" de uma comunidade (o topo mostra o nome da COMUNIDADE)
    private var listAvisosDito = false      // já escrevi no Registro de que comunidade são estes Avisos
    private var listArquivar = false        // conversa de comunidade: arquiva se ela continuar na lista (ou se não deu para sair)
    private var listTocadaTop = -1          // onde (altura na tela) estava a linha tocada na lista (para arquivar a linha certa)
    private var listAvisoRodape = ""        // o aviso de baixo da conversa que diz por que não dá para escrever (para o Registro)
    private var listApagarConversa = false  // número que não está no WhatsApp: apaga a conversa na volta para a lista

    // A lista NÃO SOBE (o WhatsApp recusou rolar para cima; MOTO EDGE em 16/12: a rodada acabou com "cheguei no topo" ainda nas
    // conversas de 04/11). Daí em diante a próxima conversa sai da tela onde a anterior foi achada e, quando ali não sobra
    // nenhuma, o app volta ao começo da lista (fecha e abre o WhatsApp) e desce até ela. As que faltam ficam anotadas (de cima
    // para baixo) para a volta seguinte ir direto à próxima. Vale para a rodada inteira.
    private var listSemSubir = false
    private val listFila = ArrayList<String>()   // conversas que faltam, na ordem da lista (anotadas ao descer do começo)
    private var listModo = 0                     // 0 normal · 1 desce do começo anotando as que faltam · 2 desce até listAlvo
    private var listAlvo = ""                    // a conversa que a descida do modo 2 procura
    private var listRecomecos = 0                // quantas vezes esta busca voltou ao começo da lista
    private var listJaNaFrente = false           // esta busca começou com o WhatsApp na frente (a lista ficou onde estava)
    private var listTopoNoInicio = false         // a descida do modo 1 começou no topo da lista
    private var listSubirTentou = 0              // tentativas seguidas de subir a lista que o WhatsApp recusou

    // DATA FORA DE ORDEM (MOTO EDGE 17/12): o WhatsApp põe na linha a hora de um aviso ("Fulano entrou usando o link do grupo")
    // sem mudar o lugar dela na lista, que segue a última mensagem de verdade; uma linha com 15:13 no meio das de 03/12 acabou a
    // rodada. Vale o lugar: a linha com data mais nova que o corte entra se as conversas logo acima dela são antigas.
    private val listPeloLugar = HashSet<String>()       // conversas que entram pelo lugar na lista (vale a rodada toda)
    private var listEspiar: ListRow? = null             // a de cima da tela tinha data nova: subi uma tela para ver as de cima dela
    private var listEspiada = ""                        // já subi para olhar acima desta conversa nesta busca (não sobe de novo)
    private val listDescidaAcima = ArrayList<ListRow>() // descida do começo: as conversas já vistas acima da tela atual

    private val DATE_NONE = -2              // conversa sem data na lista (ex.: conversa limpa): conta como a mais antiga
    private val DATE_UNKNOWN = -1
    private val DATE_OLD = 0
    private val DATE_YESTERDAY = 1
    private val DATE_TODAY = 2

    private class ListRow(val idx: Int, val name: String, val date: String, val kind: Int, val pinned: Boolean, val top: Int) {
        val key: String get() = "$name · " + date.ifEmpty { "sem data" }
    }

    /** O que uma lista tem: as conversas, se o aviso do fim aparece e o item mais de baixo (para saber se a lista andou). */
    private class Lidas(val rows: List<ListRow>, val footer: Boolean, val lastSig: String)

    /**
     * A lista de conversas lida da tela: o nó dela, as linhas que são conversas, se o aviso da criptografia (o último item da
     * lista) está aparecendo, um resumo curto para o Registro (que lista foi usada e quantas outras havia), o item mais de
     * baixo (qualquer um, conversa ou não) e o primeiro item da tela que não é conversa (ids e textos mascarados).
     */
    private class ChatList(
        val node: AccessibilityNodeInfo, val rows: List<ListRow>, val footer: Boolean, val resumo: String, val lastSig: String,
        val outro: String
    ) {
        /** A conversa mais de baixo na tela. */
        val bottom: ListRow? get() = rows.maxByOrNull { it.top }
    }

    fun setListMode(o: ListaOpts?) {
        listOpts = o
    }

    /**
     * Procura a próxima conversa (a última da lista que ainda não foi vista nesta rodada) e entra nela. O WhatsApp já está na
     * frente: na 1ª conversa a tela do app acabou de abri-lo ([jaNaFrente] = false, espera ele abrir); nas outras ele continua na
     * lista de conversas desde a conversa anterior. Logo antes de tocar na conversa avisa a tela (onListPicked), que registra e
     * espera o resultado (onListChatDone). Sem conversa para tratar: onListEnded com "fim" (chegou na data de corte), "tentar"
     * (problema passageiro) ou "pausar" (precisa de você).
     */
    fun listNext(pkg: String, done: Set<String>, seq: Long, jaNaFrente: Boolean = false) {
        isActive = false
        cancelAll()
        listCancel()
        listPkg = pkg
        listDone = done
        listSeq = seq
        listBusy = true
        listUps = 0
        listUnknownDate = ""
        listUnknownDiag = ""
        listCurName = ""
        listSub = ""
        listKind = ""
        listSoApagar = false
        listTopo = ""
        listAvisos = false
        listAvisosDito = false
        listArquivar = false
        listApagarConversa = false
        listScrolls = 0
        listStill = 0
        listBottomKey = ""
        listProgressAt = System.currentTimeMillis()
        listFirst = done.isEmpty()
        if (listFirst) {
            listTopNoted = false
            listSemSubir = false
            listFila.clear()
            listPeloLugar.clear()
        }
        listModo = 0
        listAlvo = ""
        listRecomecos = 0
        listJaNaFrente = jaNaFrente
        listSubirTentou = 0
        listEspiar = null
        listEspiada = ""
        listTabNote = ""
        listChipNote = ""
        listTabTapped = false
        listRedo = 0
        listArmTimeout()
        setStep(if (jaNaFrente) "procurando a próxima conversa na lista" else "abrindo a lista de conversas")
        scheduleList(if (jaNaFrente) 600L else 2_500L) { listPrepare(1) }
    }

    /** Prazo da busca: 4 min sem a lista andar. Cada vez que a lista desce o prazo recomeça (lista grande leva tempo). */
    private fun listArmTimeout() {
        listTimeout?.let { handler.removeCallbacks(it) }
        val t = Runnable { if (listBusy) listEnd("não achei a próxima conversa na lista em 4 min", "tentar") }
        listTimeout = t
        handler.postDelayed(t, 240_000L)
    }

    private fun listLaunch() {
        try {
            val i = packageManager.getLaunchIntentForPackage(listPkg)
                ?: Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(listPkg)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
        } catch (e: Exception) { }
    }

    private fun scheduleList(delayMs: Long, action: () -> Unit) {
        listRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            if (!listBusy) return@Runnable
            try { action() } catch (e: Exception) { listEnd("erro ao ler a lista: ${e.message}", "tentar") }
        }
        listRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun listCancel() {
        listBusy = false
        listRunnable?.let { handler.removeCallbacks(it) }
        listRunnable = null
        listTimeout?.let { handler.removeCallbacks(it) }
        listTimeout = null
    }

    /** Fim da busca sem conversa para tratar: traz o app para a frente e diz o motivo. */
    private fun listEnd(motivo: String, tipo: String) {
        if (!listBusy) return
        listCancel()
        val seq = listSeq
        setStep("voltando ao app")
        bringAppToFront(1, null)
        handler.postDelayed({
            val act = MainActivity.instance
            if (act != null) act.onListEnded(seq, motivo, tipo) else relaunchApp(true)
        }, 600L)
    }

    /** Garante que a lista de conversas está na tela: volta de conversas e de telas de dados e toca na aba Conversas se precisar. */
    private fun listPrepare(attempt: Int) {
        val root = rootInActiveWindow
        val pkgNow = root?.packageName?.toString() ?: ""
        if (root == null || pkgNow != listPkg) {
            safeRecycle(root)
            if (attempt >= 8) {
                listEnd("o ${WaHealth.name(listPkg)} não abriu na frente", "tentar")
                return
            }
            if (attempt == 3 || attempt == 6) listLaunch()
            scheduleList(1_500L) { listPrepare(attempt + 1) }
            return
        }
        val saude = WaHealth.classify(root)
        if (saude == WaHealth.BANNED || saude == WaHealth.NO_ACCOUNT) {
            safeRecycle(root)
            WaHealth.set(applicationContext, listPkg, saude)
            listEnd(WaHealth.pauseText(listPkg, saude), "pausar")
            return
        }
        // conversas selecionadas (toque longo que ficou): Voltar tira a seleção (senão tocar numa conversa só marca ela)
        val selecao = listSelectionMode(root)
        // dentro de uma conversa as mensagens também têm hora (parecem conversas): ali não é a lista, então volta
        val naConversa = !selecao && estaNaConversa(root)
        val chats = if (selecao || naConversa) null else listFindChats(root)
        val linhas = chats?.rows ?: emptyList()
        safeRecycle(chats?.node)
        if (linhas.isNotEmpty()) {
            // Atualizações (canais), Comunidades e Ligações também têm listas com hora: com OUTRA aba ligada, vai para Conversas (uma vez)
            val outra = if (listTabTapped) null else listOtherTabSelected(root)
            if (outra != null) {
                listTabTapped = true
                val aba = listFindTab(root, listOf("conversas", "chats"))
                if (aba != null) {
                    listTabNote = "estava na aba $outra: toquei em Conversas"
                    listClick(aba, "aba Conversas")
                } else {
                    listTabNote = "estava na aba $outra: apertei Voltar"
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                safeRecycle(root)
                scheduleList(1_500L) { listPrepare(attempt + 1) }
                return
            }
            safeRecycle(root)
            RunRuntime.leftChatOk = true   // a lista de conversas está na tela: nenhuma conversa ficou aberta
            listChip()
            return
        }
        if (attempt >= 8) {
            RunLog.add(applicationContext, "⚠ Lista de conversas não reconhecida (${listDiag(root)})")
            safeRecycle(root)
            listEnd("não achei a lista de conversas do WhatsApp na tela", "tentar")
            return
        }
        // em outra aba (Atualizações, Comunidades, Ligações): toca em Conversas; numa conversa ou tela de dados: volta
        val aba = if (selecao || naConversa) null else listFindTab(root, listOf("conversas", "chats"))
        if (aba != null && attempt % 2 == 1) listClick(aba, "aba Conversas") else performGlobalAction(GLOBAL_ACTION_BACK)
        safeRecycle(root)
        scheduleList(1_500L) { listPrepare(attempt + 1) }
    }

    /** Lista com conversas selecionadas (aparecem os botões de arquivar/fixar no topo)? */
    private fun listSelectionMode(root: AccessibilityNodeInfo): Boolean {
        val marcas = setOf("arquivar", "archive", "arquivar conversa", "archive chat", "desarquivar", "unarchive")
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 300) {
                val node = q.removeFirst()
                n++
                val cls = node.className?.toString() ?: ""
                if (cls.contains("RecyclerView") || cls.contains("ListView")) continue
                if (norm(node.contentDescription?.toString() ?: "").trim() in marcas) return true
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
        return false
    }

    /** O filtro da lista tem que ser "Todas" (outro filtro ligado esconderia conversas). Só toca se não estiver ligado. */
    private fun listChip() {
        val root = rootInActiveWindow
        if (root == null) {
            scheduleList(800L) { listToBottom(0) }
            return
        }
        var tocou = false
        // nas versões novas do WhatsApp os filtros ficam no começo da própria lista (e rolam junto com ela)
        val chip = findChip(root, listOf("todas", "all")) ?: listFindChipInList(root, listOf("todas", "all"))
        if (chip != null) {
            val pai = chip.parent
            val ligado = chip.isChecked || chip.isSelected || (pai != null && (pai.isChecked || pai.isSelected))
            if (!ligado) tocou = listClick(chip, "filtro Todas")
            listChipNote = if (ligado) "filtro Todas ligado" else if (tocou) "liguei o filtro Todas" else "não consegui ligar o filtro Todas"
        } else {
            listChipNote = "filtro Todas não apareceu na tela"
        }
        // a lista não sobe e o WhatsApp ficou na frente: ela continua na tela onde a conversa anterior foi achada (o que tem
        // embaixo já foi visto), então a próxima sai daqui mesmo; descer até o fim deixaria as que faltam em cima, fora do alcance
        val daqui = listSemSubir && listJaNaFrente && listModo == 0 && chip == null
        safeRecycle(root)
        scheduleList(if (tocou) 1_500L else 300L) { if (daqui) listPick() else listToBottom(0) }
    }

    /** Filtro (chip) pelo texto também DENTRO da lista; só vale o que tem jeito de filtro (marcável), não o nome de uma conversa. */
    private fun listFindChipInList(root: AccessibilityNodeInfo, nomes: List<String>): AccessibilityNodeInfo? {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var vistos = 0
        while (q.isNotEmpty() && vistos < 800) {
            val n = q.removeFirst()
            vistos++
            val t = norm((n.text?.toString() ?: "").trim())
            val d = norm((n.contentDescription?.toString() ?: "").trim())
            if (t in nomes || d in nomes) {
                val cls = n.className?.toString() ?: ""
                val pai = n.parent
                val jeitoDeFiltro = n.isCheckable || cls.contains("Chip") || cls.contains("CompoundButton") ||
                    cls.contains("RadioButton") || cls.contains("ToggleButton") || (pai != null && pai.isCheckable)
                if (jeitoDeFiltro) return n
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return null
    }

    /** O rótulo de um item da tela para comparar com o nome de uma aba: o texto, ou a descrição até a vírgula ("Atualizações, 3 novas"). */
    private fun listLabel(n: AccessibilityNodeInfo): String {
        val t = norm((n.text?.toString() ?: "").trim())
        if (t.isNotEmpty()) return t
        return norm((n.contentDescription?.toString() ?: "").substringBefore(',').trim())
    }

    /** Uma aba de baixo pelo nome (Conversas...), fora das listas; só vale o que dá para tocar. */
    private fun listFindTab(root: AccessibilityNodeInfo, nomes: List<String>): AccessibilityNodeInfo? {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var vistos = 0
        while (q.isNotEmpty() && vistos < 800) {
            val n = q.removeFirst()
            vistos++
            val cls = n.className?.toString() ?: ""
            if (cls.contains("RecyclerView") || cls.contains("ListView")) continue
            if (listLabel(n) in nomes && (n.isClickable || n.parent?.isClickable == true)) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return null
    }

    /** A aba de baixo que está ligada, se NÃO for Conversas (Atualizações, Comunidades, Ligações, Ferramentas); null = Conversas ou não sei. */
    private fun listOtherTabSelected(root: AccessibilityNodeInfo): String? {
        val outras = setOf(
            "atualizacoes", "updates", "status", "comunidades", "communities", "ligacoes", "chamadas", "calls", "ferramentas", "tools"
        )
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var vistos = 0
        while (q.isNotEmpty() && vistos < 800) {
            val n = q.removeFirst()
            vistos++
            val cls = n.className?.toString() ?: ""
            if (cls.contains("RecyclerView") || cls.contains("ListView")) continue
            if (listLabel(n) in outras) {
                val pai = n.parent
                if (n.isSelected || n.isChecked || (pai != null && (pai.isSelected || pai.isChecked))) {
                    val t = (n.text?.toString() ?: "").trim()
                    return t.ifEmpty { (n.contentDescription?.toString() ?: "").substringBefore(',').trim() }.take(30)
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return null
    }

    /**
     * Desce a lista até o fim (a conversa mais antiga fica embaixo). Quando a lista para de descer, espera um pouco e tenta de
     * novo (o WhatsApp pode estar carregando mais conversas). É o fim quando ela não anda mais: na 1ª conversa da rodada depois
     * de 5 tentativas; nas outras (a lista já foi carregada) 1 tentativa com o aviso da criptografia na tela (o último item da
     * lista) ou 2 sem ele.
     */
    private fun listToBottom(n: Int) {
        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() != listPkg) {
            safeRecycle(root)
            listEnd("saí do WhatsApp ao descer a lista", "tentar")
            return
        }
        if (n == 0) {
            setStep("descendo a lista de conversas")
            listScrolls = 0
            listStill = 0
            listDescidaAcima.clear()
        }
        val chats = listFindChats(root)
        if (chats == null) {
            safeRecycle(root)
            listEnd("não achei a lista de conversas ao descer", "tentar")
            return
        }
        // a conversa mais de baixo agora (e o último item, conversa ou não): se mudou desde a tentativa anterior, a lista desceu
        val baixo = (chats.bottom?.key ?: "") + "|" + chats.lastSig
        if (n > 0) {
            if (baixo != listBottomKey) {
                listScrolls++
                listStill = 0
                listArmTimeout()
                val agora = System.currentTimeMillis()
                if (agora - listProgressAt > 60_000L) {
                    listProgressAt = agora
                    MainActivity.instance?.onListProgress(listSeq)   // lista grande: o vigia do app espera mais
                }
            } else {
                listStill++
            }
        }
        listBottomKey = baixo
        if (listModo != 0) {
            if (n == 0) listTopoNoInicio = listNoTopo(root, chats.node)
            // descendo do começo (a lista não sobe): anota as que faltam; para quando a mais de baixo que falta aparece com uma
            // já vista embaixo dela (dali para baixo tudo já foi visto) ou, no modo 2, quando a conversa procurada aparece
            if (listModoTela(chats.rows)) {
                RunLog.add(applicationContext, "📜 Do começo da lista: desci $listScrolls " + (if (listScrolls == 1) "tela" else "telas") + " até a próxima conversa")
                safeRecycle(chats.node)
                safeRecycle(root)
                scheduleList(800L) { listPick() }
                return
            }
        }
        val moveu = try { chats.node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) } catch (e: Exception) { false }
        safeRecycle(chats.node)
        safeRecycle(root)
        val paciencia = if (listFirst) 5 else if (chats.footer) 1 else 2
        val motivo = when {
            n >= 3000 -> "parei no limite de rolagens"
            listStill >= paciencia -> if (chats.footer) "cheguei no fim da lista" else "a lista parou de descer; tentei $paciencia vezes"
            else -> ""
        }
        if (motivo.isEmpty()) {
            // andando: segue logo; parada (fim do que o WhatsApp já carregou): espera ele carregar mais e tenta de novo
            scheduleList(if (moveu && listStill == 0) 350L else if (listFirst) 1_500L else 1_200L) { listToBottom(n + 1) }
            return
        }
        if (listFirst) {
            // 1ª conversa da rodada: o Registro mostra até onde a lista desceu (para saber o que houve se parar cedo).
            // Linhas curtas: o painel guarda até 220 letras de cada linha.
            val partes = mutableListOf("desci $listScrolls " + (if (listScrolls == 1) "tela" else "telas") + " ($motivo)")
            partes.add("última conversa: " + (chats.bottom?.date?.let { if (it.isEmpty()) "sem data" else "\"${it.take(20)}\"" } ?: "nenhuma reconhecida"))
            if (listRedo == 0 && listTabNote.isNotEmpty()) partes.add(listTabNote)
            if (listRedo == 0 && listChipNote.isNotEmpty()) partes.add(listChipNote)
            RunLog.add(applicationContext, (if (listRedo > 0) "📜 Lista (de novo): " else "📜 Lista: ") + partes.joinToString(" · "))
            if (listRedo == 0) RunLog.add(applicationContext, "📜 Lista usada: " + chats.resumo)
            if (listRedo == 0 && chats.outro.isNotEmpty()) RunLog.add(applicationContext, "📜 Item da lista que não é conversa: ${chats.outro}")
        } else if (listModo == 0 && listScrolls >= 3 && !listTopNoted) {
            // as conversas seguintes saem da lista que ficou na tela; se ela voltou para o começo, o Registro conta (uma vez)
            listTopNoted = true
            RunLog.add(applicationContext, "📜 A lista tinha voltado para o começo: desci $listScrolls telas de novo")
        }
        scheduleList(1_000L) { listPick() }
    }

    /**
     * A lista de conversas da tela. O WhatsApp deixa outras listas carregadas ao mesmo tempo (os filtros; Atualizações,
     * Comunidades e Ligações fora da tela): vale a lista que APARECE na tela com mais linhas de conversa (nome + data); empate =
     * a mais alta. Só se nenhuma lista aparecer na tela, fica com a que tem mais conversas.
     */
    private fun listFindChats(root: AccessibilityNodeInfo): ChatList? {
        val todas = mutableListOf<AccessibilityNodeInfo>()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var vistos = 0
        while (q.isNotEmpty() && vistos < 5000) {
            val n = q.removeFirst()
            vistos++
            val cls = n.className?.toString() ?: ""
            if (cls.contains("RecyclerView") || cls.contains("ListView")) todas.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        if (todas.isEmpty()) return null
        val b = Rect()
        val largura = resources.displayMetrics.widthPixels
        val naTela = todas.filter {
            it.getBoundsInScreen(b)
            it.isVisibleToUser && b.width() > 0 && b.height() > 0 && b.right > 0 && (largura <= 0 || b.left < largura)
        }
        var melhor: AccessibilityNodeInfo? = null
        var melhorLidas = Lidas(emptyList(), false, "")
        var melhorOutro = ""
        var melhorAltura = 0
        var melhorPontos = -1L
        for (c in naTela.ifEmpty { todas }) {
            c.getBoundsInScreen(b)
            val outro = StringBuilder()
            val lidas = listParse(c, outro)
            val pontos = (lidas.rows.size.toLong() shl 24) + b.height().coerceIn(0, 0xFFFFFF)
            if (pontos > melhorPontos) {
                melhorPontos = pontos
                melhor = c
                melhorLidas = lidas
                melhorOutro = outro.toString()
                melhorAltura = b.height()
            }
        }
        val no = melhor ?: return null
        val linhas = melhorLidas.rows
        val semData = linhas.count { it.kind == DATE_NONE }
        val cls = (no.className?.toString() ?: "").substringAfterLast('.')
        val id = (no.viewIdResourceName ?: "").substringAfterLast('/')
        val resumo = cls + (if (id.isNotEmpty()) "#$id" else "") + ", ${no.childCount} itens, ${linhas.size} conversas" +
            (if (semData > 0) " ($semData sem data)" else "") + ", ${melhorAltura}px" +
            (if (melhorLidas.footer) ", aviso do fim na tela" else "") +
            " (listas na tela: ${naTela.size}; fora: ${todas.size - naTela.size})"
        return ChatList(no, linhas, melhorLidas.footer, resumo, melhorLidas.lastSig, melhorOutro)
    }

    /** Escolhe a conversa: a de baixo que ainda não foi vista. Se ela for mais nova que a data de corte, a rodada acabou. */
    private fun listPick() {
        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() != listPkg) {
            safeRecycle(root)
            listEnd("saí do WhatsApp ao ler a lista", "tentar")
            return
        }
        val chats = listFindChats(root)
        if (chats == null) {
            safeRecycle(root)
            listEnd("não achei a lista de conversas", "tentar")
            return
        }
        val list = chats.node
        setStep("lendo a lista de conversas")
        val corte = ListaData.corte(listOpts ?: RunRuntime.lista)   // entram as conversas desta data e as mais antigas
        val ordem = chats.rows.sortedBy { it.top }   // de cima para baixo
        val linhas = ordem.asReversed()   // de baixo para cima
        val feitos = listFeitos()
        // subi uma tela para ver as conversas logo acima de uma com data mais nova que o corte (ela era a de cima da tela)
        val espiada = listEspiar
        listEspiar = null
        if (espiada != null && ordem.none { it.key == espiada.key }) {
            // ela ficou embaixo, fora da tela: as de baixo desta tela são as que ficam logo acima dela na lista
            val acima = listAcima(ordem, ordem.size, corte, feitos)
            if (listDataForaDeOrdem(acima, corte) == true) {
                // antiga pelo lugar: fica anotada (entra nela quando aparecer) e desce de volta até ela
                listAnotarPeloLugar(espiada, acima, corte)
                try { list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) } catch (e: Exception) { }
                safeRecycle(list)
                safeRecycle(root)
                scheduleList(900L) { listPick() }
                return
            }
            listFimPelaData(
                espiada, corte, if (acima.isEmpty()) "não há conversa acima dela" else "as conversas logo acima dela também são mais novas",
                chats.footer, list, root
            )
            return
        }
        for (r in linhas) {
            if (r.key in listDone || r.pinned || listIgnoredName(r.name)) continue
            val dia = listDia(r)
            if (dia <= 0) {
                if (listUnknownDate.isEmpty()) listUnknownDate = r.date
                continue
            }
            if (dia > corte && r.key !in listPeloLugar) {
                // já tratada nesta rodada e voltou com data nova (a hora do que o app fez nela, ex. a mensagem que ficou no
                // lugar ou "Você saiu"): não trata de novo nem acaba a rodada por ela
                if (r.name in feitos) continue
                // mais nova que o corte: pode ser só a data fora de ordem (vale o lugar). Decide pelas conversas logo acima dela
                val acima = listAcima(ordem, ordem.indexOf(r), corte, feitos)
                val fora = listDataForaDeOrdem(acima, corte)
                if (fora == false) {
                    listFimPelaData(r, corte, "as conversas logo acima dela também são mais novas", chats.footer, list, root)
                    return
                }
                if (fora == null) {
                    // é a de cima da tela: sobe uma tela para ver as conversas acima dela (uma vez por conversa nesta busca)
                    if (listEspiada != r.key) {
                        val subiu = if (listUps < 120) {
                            try { list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) } catch (e: Exception) { false }
                        } else false
                        if (subiu) {
                            listEspiada = r.key
                            listEspiar = r
                            listUps++
                            listSubirTentou = 0
                            safeRecycle(list)
                            safeRecycle(root)
                            scheduleList(900L) { listPick() }
                            return
                        }
                        val noTopo = listUps >= 120 || listNoTopo(root, list)
                        if (!noTopo && listSubirTentou < 1) {
                            // pode ter sido na hora em que a lista ainda andava: lê a tela de novo e tenta mais uma vez
                            listSubirTentou++
                            safeRecycle(list)
                            safeRecycle(root)
                            scheduleList(1_200L) { listPick() }
                            return
                        }
                        if (!noTopo) {
                            // a lista não sobe: volta ao começo e desce anotando (ali as conversas de cima dela aparecem antes)
                            listEspiada = r.key
                            listNaoSobe(list, linhas)
                            safeRecycle(list)
                            safeRecycle(root)
                            listVoltarAoComeco(corte)
                            return
                        }
                        listFimPelaData(r, corte, "é a de cima da lista", chats.footer, list, root)
                        return
                    }
                    listFimPelaData(r, corte, "não deu para ver as conversas acima dela", chats.footer, list, root)
                    return
                }
                listAnotarPeloLugar(r, acima, corte)   // antiga pelo lugar na lista: entra nela
            }
            // a mais antiga que falta: entra nela
            val act = MainActivity.instance
            if (act == null) {
                safeRecycle(list)
                safeRecycle(root)
                listCancel()
                relaunchApp(true)
                return
            }
            if (!act.onListPicked(listSeq, r.key, r.name)) {
                // a tela do app não quer mais (pausou ou finalizou enquanto a lista era lida)
                safeRecycle(list)
                safeRecycle(root)
                listCancel()
                return
            }
            listCancel()   // a busca acabou: daqui em diante é o caminho de sempre (setWaiting + tryActOnScreen)
            listCurName = r.name
            listSub = ""
            listKind = ""
            listSoApagar = false
            listTopo = ""
            listAvisos = comEhAvisos(r.name)
            listAvisosDito = false
            listArquivar = false
            listApagarConversa = false
            listTocadaTop = r.top
            comOks = 0
            RunRuntime.listComFalha = false
            setWaiting(true)
            scheduleCheck(2_500L, 1)   // a conversa abre rápido a partir da lista: olha a tela antes (ainda carregando = olha de novo)
            setStep("abrindo a conversa")
            val row = try { list.getChild(r.idx) } catch (e: Exception) { null }
            val ok = row != null && clickRow(row)
            safeRecycle(row)
            safeRecycle(list)
            safeRecycle(root)
            if (!ok) {
                RunLog.add(applicationContext, "⚠ Não consegui tocar na conversa da lista")
                safeFinish("retry_env")
            }
            return
        }
        // nenhuma conversa nova nesta tela: sobe um pouco (as de baixo já foram vistas nesta rodada)
        val subiu = if (listUps < 120) {
            try { list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) } catch (e: Exception) { false }
        } else false
        if (subiu) {
            safeRecycle(list)
            safeRecycle(root)
            listUps++
            listSubirTentou = 0
            scheduleList(900L) { listPick() }
            return
        }
        // não subiu. No topo da lista é o fim de verdade; fora dele o WhatsApp recusou rolar para cima. Antes de concluir
        // qualquer coisa, lê a tela de novo e tenta mais uma vez (pode ter sido na hora em que a lista ainda andava).
        val noTopo = listUps >= 120 || listNoTopo(root, list)
        if (!noTopo && listSubirTentou < 1) {
            listSubirTentou++
            safeRecycle(list)
            safeRecycle(root)
            scheduleList(1_200L) { listPick() }
            return
        }
        if (listUnknownDate.isNotEmpty() && listDone.isEmpty()) {
            safeRecycle(list)
            safeRecycle(root)
            RunLog.add(applicationContext, "⚠ Data não reconhecida na lista: \"${listUnknownDate.take(24)}\" ($listUnknownDiag)")
            listEnd("não reconheci a data das conversas (ex.: \"${listUnknownDate.take(24)}\")", "pausar")
            return
        }
        if (noTopo) {
            safeRecycle(list)
            safeRecycle(root)
            listEnd("a lista acabou (cheguei no topo)", "fim")
            return
        }
        listNaoSobe(list, linhas)
        safeRecycle(list)
        safeRecycle(root)
        listVoltarAoComeco(corte)
    }

    /** A lista não sobe: na 1ª vez da rodada o Registro conta como ela estava (para entender o que o WhatsApp fez). */
    private fun listNaoSobe(list: AccessibilityNodeInfo, linhas: List<ListRow>) {
        if (listSemSubir) return
        listSemSubir = true
        val pos = listPosicoes(list)
        val total = try { list.collectionInfo?.rowCount ?: -1 } catch (e: Exception) { -1 }
        RunLog.add(
            applicationContext,
            "📜 A lista não subiu (ações dela: ${listAcoes(list)}" +
                (if (pos != null) "; itens ${pos.first + 1}–${pos.last + 1}" + (if (total > 0) " de $total" else "") else "") +
                "; na tela ${linhas.size} conversas, ${linhas.count { it.key in listDone }} já vistas): volto ao começo dela e desço até a próxima"
        )
    }

    /** O dia da conversa (aaaammdd) pela data da linha: sem data = 1 (conta como a mais antiga); 0 = data que não consegui ler. */
    private fun listDia(r: ListRow): Int = when (r.kind) {
        DATE_UNKNOWN -> 0
        DATE_NONE -> 1
        else -> listDateYmd(r.date)
    }

    /** Os nomes das conversas já tratadas nesta rodada (a chave de cada uma é "nome · data"). */
    private fun listFeitos(): Set<String> = listDone.mapTo(HashSet()) { it.substringBeforeLast(" · ") }

    /**
     * As conversas logo acima da posição [i] de [ordem] (de cima para baixo), com o dia de cada uma: as mais perto primeiro,
     * até 3. Não contam: fixadas, as que a rodada nunca mexe, as de data ilegível e as já tratadas nesta rodada ([feitos]) que
     * voltaram com data mais nova que o corte (a hora do que o app fez nelas).
     */
    private fun listAcima(ordem: List<ListRow>, i: Int, corte: Int, feitos: Set<String>): List<Pair<ListRow, Int>> {
        val out = ArrayList<Pair<ListRow, Int>>()
        var k = minOf(i, ordem.size) - 1
        while (k >= 0 && out.size < 3) {
            val o = ordem[k]
            k--
            if (o.pinned || listIgnoredName(o.name)) continue
            val d = listDia(o)
            if (d <= 0 || (d > corte && o.name in feitos)) continue
            out.add(o to d)
        }
        return out
    }

    /**
     * Data fora de ordem? A linha mostra uma data mais nova que o corte, mas a lista segue a última mensagem de verdade e o
     * WhatsApp põe na linha a hora de avisos ("Fulano entrou usando o link do grupo") sem mudar o lugar dela. true = a maioria
     * das conversas logo acima dela ([acima]) é do corte ou mais antiga: ela é antiga pelo lugar e entra na rodada; false = as de
     * cima também são mais novas (chegou nas conversas novas); null = não há conversa acima dela para comparar. Empate: vale a
     * mais perto.
     */
    private fun listDataForaDeOrdem(acima: List<Pair<ListRow, Int>>, corte: Int): Boolean? {
        if (acima.isEmpty()) return null
        val antigas = acima.count { it.second <= corte }
        val novas = acima.size - antigas
        return if (antigas != novas) antigas > novas else acima[0].second <= corte
    }

    /** A conversa entra pelo lugar na lista (data fora de ordem): fica anotada na rodada e o Registro conta uma vez. */
    private fun listAnotarPeloLugar(r: ListRow, acima: List<Pair<ListRow, Int>>, corte: Int) {
        if (!listPeloLugar.add(r.key)) return
        val perto = acima.firstOrNull { it.second <= corte }
        val entre = when {
            perto == null -> "conversas mais antigas"
            perto.first.kind == DATE_NONE -> "conversas sem data"
            else -> "conversas de " + ListaData.texto(perto.second)
        }
        RunLog.add(
            applicationContext,
            ("📜 Data fora de ordem: \"${r.name.take(40)}\" mostra ${r.date.take(12)}, mas está entre $entre: entra na rodada (vale o lugar na lista)").take(220)
        )
    }

    /**
     * Chegou nas conversas mais novas que a data da rodada ([r] e as de cima dela): a rodada acabou. Na 1ª conversa, sem o aviso
     * do fim da lista na tela, a lista pode ter parado de descer antes da hora: desce de novo (até 2 vezes).
     */
    private fun listFimPelaData(
        r: ListRow, corte: Int, porque: String, rodape: Boolean, list: AccessibilityNodeInfo, root: AccessibilityNodeInfo
    ) {
        safeRecycle(list)
        safeRecycle(root)
        if (listFirst && !rodape && listUps == 0 && listRedo < 2) {
            listRedo++
            scheduleList(2_000L) { listToBottom(0) }
            return
        }
        // daqui para cima as conversas são mais novas que a data da rodada: ficam como estão
        val qual = when (r.kind) {
            DATE_TODAY -> "hoje"
            DATE_YESTERDAY -> "ontem"
            else -> ListaData.texto(listDia(r))
        }
        RunLog.add(applicationContext, ("📜 Fim pela data: \"${r.name.take(40)}\" mostra ${r.date.take(12)} e $porque").take(220))
        listEnd("cheguei nas conversas de $qual (esta rodada ia até as de ${ListaData.texto(corte)})", "fim")
    }

    /**
     * A lista não sobe e nesta tela não falta conversa: volta ao começo da lista (Voltar na lista fecha o WhatsApp; aberto de
     * novo, ele mostra a lista do começo) e desce até a próxima. Vai direto à mais de baixo das anotadas na última descida do
     * começo (modo 2) ou desce anotando (modo 1). No máximo 2 voltas por busca; se não adiantar, a tela do app tenta de novo.
     */
    private fun listVoltarAoComeco(corte: Int) {
        if (listModo == 2) listFila.clear()   // desci até o fim e a conversa anotada não apareceu: as anotações ficaram velhas
        if (listModo == 1 && listFila.none { it !in listDone }) {
            // desci do começo ao fim anotando e não falta nenhuma: a rodada acabou de verdade (se a descida começou no topo)
            if (listTopoNoInicio) listEnd("a lista acabou: desci do começo ao fim e não falta conversa até as de ${ListaData.texto(corte)}", "fim")
            else listEnd("não consegui voltar ao começo da lista para procurar a próxima conversa", "tentar")
            return
        }
        if (listRecomecos >= 2) {
            listEnd("não achei a próxima conversa (a lista não sobe e descer do começo não adiantou)", "tentar")
            return
        }
        val alvo = listFila.lastOrNull { it !in listDone }
        if (alvo != null) {
            listModo = 2
            listAlvo = alvo
        } else {
            listModo = 1
            listFila.clear()
        }
        listRecomecos++
        listUps = 0
        listSubirTentou = 0
        setStep("voltando ao começo da lista de conversas")
        try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (e: Exception) { }
        scheduleList(1_500L) {
            listLaunch()
            scheduleList(2_500L) { listPrepare(1) }
        }
    }

    /** Descida do começo da lista (que não sobe): anota as conversas desta tela que faltam e diz se é para parar aqui. */
    private fun listModoTela(rows: List<ListRow>): Boolean {
        val corte = ListaData.corte(listOpts ?: RunRuntime.lista)
        val tela = rows.sortedBy { it.top }
        // para a data fora de ordem contam também as conversas das telas anteriores (as que ficaram acima desta)
        val chaves = tela.mapTo(HashSet()) { it.key }
        val antes = listDescidaAcima.filter { it.key !in chaves }
        val ordem = antes + tela
        val feitos = listFeitos()
        val faltam = tela.filterIndexed { i, r -> listFalta(r, corte, ordem, antes.size + i, feitos) }
        listDescidaAcima.clear()
        listDescidaAcima.addAll(ordem.takeLast(30))
        if (listModo == 1) for (r in faltam) if (r.key !in listFila && listFila.size < 600) listFila.add(r.key)
        if (listModo == 2 && tela.any { it.key == listAlvo }) return true
        val ultima = faltam.lastOrNull() ?: return false
        return tela.any { it.top > ultima.top && it.key in listDone }
    }

    /**
     * A conversa ainda falta nesta rodada (as mesmas regras de listPick): não vista, não fixada e com data até o corte, ou mais
     * nova mas antiga pelo lugar na lista (data fora de ordem: as de cima dela em [ordem], antes da posição [i], são antigas).
     */
    private fun listFalta(r: ListRow, corte: Int, ordem: List<ListRow>, i: Int, feitos: Set<String>): Boolean {
        if (r.key in listDone || r.pinned || listIgnoredName(r.name)) return false
        val dia = listDia(r)
        if (dia <= 0) return false
        if (dia <= corte || r.key in listPeloLugar) return true
        if (r.name in feitos) return false   // já tratada nesta rodada (a data nova é do que o app fez nela)
        val acima = listAcima(ordem, i, corte, feitos)
        if (listDataForaDeOrdem(acima, corte) != true) return false
        listAnotarPeloLugar(r, acima, corte)
        return true
    }

    /**
     * A lista está no começo? Pela posição dos itens (o RecyclerView conta à acessibilidade a posição de cada linha) ou, sem
     * ela, pelo filtro Todas na tela (nas versões novas do WhatsApp os filtros são o 1º item da lista).
     */
    private fun listNoTopo(root: AccessibilityNodeInfo, list: AccessibilityNodeInfo): Boolean {
        val pos = listPosicoes(list)
        if (pos != null) return pos.first == 0
        return (findChip(root, listOf("todas", "all")) ?: listFindChipInList(root, listOf("todas", "all"))) != null
    }

    /** Posições na lista (no adaptador) dos itens que aparecem na tela; null = a lista não informa. */
    private fun listPosicoes(list: AccessibilityNodeInfo): IntRange? {
        var menor = Int.MAX_VALUE
        var maior = -1
        for (i in 0 until list.childCount) {
            val c = list.getChild(i) ?: continue
            val p = try { c.collectionItemInfo?.rowIndex } catch (e: Exception) { null }
            safeRecycle(c)
            if (p != null && p >= 0) {
                if (p < menor) menor = p
                if (p > maior) maior = p
            }
        }
        return if (maior >= 0) menor..maior else null
    }

    /** As rolagens que a lista diz aceitar (para o Registro): "desce", "sobe", "desce+sobe" ou "nenhuma". */
    private fun listAcoes(list: AccessibilityNodeInfo): String {
        val ids = try { list.actionList.map { it.id } } catch (e: Exception) { return "?" }
        return listOfNotNull(
            if (AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in ids) "desce" else null,
            if (AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in ids) "sobe" else null
        ).joinToString("+").ifEmpty { "nenhuma" }
    }

    /** Conversas que a rodada nunca mexe: Meta AI, o WhatsApp oficial e a conversa com você mesmo. */
    private fun listIgnoredName(nome: String): Boolean {
        val n = norm(nome).trim()
        // "Arquivadas": a linha que leva às conversas arquivadas (aparece depois que a rodada arquiva uma comunidade)
        return n == "meta ai" || n == "whatsapp" || n.endsWith("(voce)") || n.endsWith("(you)") || n == "arquivadas" || n == "archived"
    }

    /**
     * As linhas de uma lista que são conversas (nome + data, ou nome de conversa sem data), se o aviso da criptografia (o último
     * item da lista) aparece e o item mais de baixo. [outro] recebe o primeiro item que não é conversa (ids e textos mascarados).
     */
    private fun listParse(list: AccessibilityNodeInfo, outro: StringBuilder? = null): Lidas {
        val out = mutableListOf<ListRow>()
        var rodape = false
        var ultimo = ""
        var ultimoTop = Int.MIN_VALUE
        val b = Rect()
        for (i in 0 until list.childCount) {
            val row = list.getChild(i) ?: continue
            row.getBoundsInScreen(b)
            val infos = mutableListOf<NodeInfo>()
            flatten(row, 0, infos)
            safeRecycle(row)
            if (b.top >= ultimoTop) {
                ultimoTop = b.top
                ultimo = infos.filter { it.text.isNotBlank() }.take(3).joinToString("/") { it.text.trim().take(30) }
            }
            val r = parseListRow(i, infos, b.top)
            if (r == null) {
                // "Suas mensagens pessoais são protegidas com a criptografia de ponta a ponta" fica embaixo da última conversa
                val aviso = infos.any { val t = norm(it.text + " " + it.desc); t.contains("ponta a ponta") || t.contains("end-to-end") }
                if (aviso) rodape = true
                else if (outro != null && outro.isEmpty() && infos.isNotEmpty()) {
                    outro.append(
                        infos.take(8).joinToString(" ") { "${it.id.substringAfterLast('/').ifEmpty { it.cls.substringAfterLast('.') }}=${mask(it.text.take(12))}" }
                            .take(150)
                    )
                }
                continue
            }
            if (r.kind == DATE_UNKNOWN && listUnknownDiag.isEmpty()) {
                listUnknownDiag = infos.take(10).joinToString(" ") { "${it.id.substringAfterLast('/').ifEmpty { "-" }}=${mask(it.text.take(16))}" }
            }
            out.add(r)
        }
        return Lidas(out, rodape, ultimo)
    }

    /** Uma linha da lista: nome, data (texto como aparece), tipo da data e se está fixada. null = não é uma conversa. */
    private fun parseListRow(idx: Int, infos: List<NodeInfo>, top: Int): ListRow? {
        val fixada = infos.any { i ->
            val id = i.id.substringAfterLast('/')
            (i.cls.contains("Image") && (norm(i.desc).contains("fixad") || norm(i.desc).contains("pinned"))) ||
                (id.contains("pin") && !id.contains("spin"))
        }
        // a data: pelo id da linha ("..._date") ou por um texto com cara de data/hora
        val dataNo = infos.firstOrNull { it.id.contains("date") && it.text.isNotBlank() }
            ?: infos.firstOrNull { it.text.isNotBlank() && listDateKind(it.text) != DATE_UNKNOWN }
        if (dataNo == null) {
            // sem data (conversa limpa, sem mensagens): só vale como conversa a linha com o nome no id das conversas da lista
            val nomeId = infos.firstOrNull { it.text.isNotBlank() && it.id.contains("conversations_row") && it.id.contains("name") }
                ?: return null
            val nome = nomeId.text.trim()
            val n = norm(nome)
            if (n == "arquivadas" || n == "archived") return null
            return ListRow(idx, nome, "", DATE_NONE, fixada, top)
        }
        val nomeNo = infos.firstOrNull { it.text.isNotBlank() && (it.id.contains("contact_name") || it.id.endsWith("/name")) }
            ?: infos.firstOrNull {
                it !== dataNo && it.text.isNotBlank() && listDateKind(it.text) == DATE_UNKNOWN && !it.text.trim().matches(onlyDigits)
            }
            ?: return null
        val nome = nomeNo.text.trim()
        val n = norm(nome)
        if (n == "arquivadas" || n == "archived") return null
        val data = dataNo.text.trim()
        return ListRow(idx, nome, data, listDateKind(data), fixada, top)
    }

    private val reHora = Regex("""^\d{1,2}[:h]\d{2}(\s?[ap]\.?\s?m\.?)?$""")
    private val reData = Regex("""^(\d{1,2}/\d{1,2}(/\d{2,4})?|\d{1,2}\.\d{1,2}\.\d{2,4}|\d{1,2}-\d{1,2}-\d{2,4}|\d{4}-\d{1,2}-\d{1,2})$""")
    // dia da semana como aparece na lista (sem acento) -> Calendar.SUNDAY..SATURDAY
    private val diaDaSemana: Map<String, Int> = HashMap<String, Int>().apply {
        fun poe(dia: Int, vararg nomes: String) { for (n in nomes) put(n, dia) }
        poe(Calendar.SUNDAY, "domingo", "dom", "sunday", "sun")
        poe(Calendar.MONDAY, "segunda", "segunda-feira", "seg", "monday", "mon")
        poe(Calendar.TUESDAY, "terca", "terca-feira", "ter", "tuesday", "tue")
        poe(Calendar.WEDNESDAY, "quarta", "quarta-feira", "qua", "wednesday", "wed")
        poe(Calendar.THURSDAY, "quinta", "quinta-feira", "qui", "thursday", "thu")
        poe(Calendar.FRIDAY, "sexta", "sexta-feira", "sex", "friday", "fri")
        poe(Calendar.SATURDAY, "sabado", "sab", "saturday", "sat")
    }

    /** O texto da data da lista sem acento, sem espaço especial e sem o ponto do fim ("Sáb." -> "sab"). */
    private fun listDateNorm(raw: String): String =
        norm(raw).replace('\u00a0', ' ').replace('\u202f', ' ').trim().removeSuffix(".").trim()

    /** Data da lista: hora (hoje), "Ontem", dia da semana ou dd/mm/aaaa (mais antiga). */
    private fun listDateKind(raw: String): Int {
        val t = listDateNorm(raw)
        if (t.isEmpty()) return DATE_UNKNOWN
        if (t == "hoje" || t == "today" || reHora.matches(t)) return DATE_TODAY
        if (t == "ontem" || t == "yesterday") return DATE_YESTERDAY
        if (diaDaSemana.containsKey(t) || reData.matches(t)) return DATE_OLD
        return DATE_UNKNOWN
    }

    /**
     * O dia de uma conversa da lista como aaaammdd, pelo relógio do celular: hora = hoje; "Ontem" = ontem; dia da semana = o
     * último dia com esse nome (de 1 a 7 dias atrás); dd/mm/aaaa = a própria data, na ordem de data do celular.
     * 0 = não deu para saber (a conversa é pulada, como antes).
     */
    private fun listDateYmd(raw: String): Int {
        val hoje = Calendar.getInstance()
        when (listDateKind(raw)) {
            DATE_TODAY -> return ListaData.ymd(hoje)
            DATE_YESTERDAY -> return ListaData.hojeMenos(1)
            DATE_UNKNOWN -> return 0
        }
        val t = listDateNorm(raw)
        val dow = diaDaSemana[t]
        if (dow != null) {
            val atras = (hoje.get(Calendar.DAY_OF_WEEK) - dow + 7) % 7
            return ListaData.hojeMenos(if (atras == 0) 7 else atras)
        }
        val partes = t.split('/', '.', '-')
        if (partes.size !in 2..3 || partes.any { it.isEmpty() || it.length > 4 || !it.all { c -> c in '0'..'9' } }) return 0
        val n = partes.map { it.toInt() }
        val hojeYmd = ListaData.ymd(hoje)
        if (partes[0].length == 4) {   // aaaa-mm-dd
            return if (n.size == 3) listValidYmd(n[0], n[1], n[2], hojeYmd) else 0
        }
        var ano = if (n.size == 3) n[2] else 0
        if (n.size == 3 && partes[2].length <= 2) ano += 2000
        // dia e mês na ordem do celular (no Brasil, dia primeiro); se não fechar (mês 13, data no futuro), tenta a outra ordem
        val mesPrimeiro = listMonthFirst()
        val a = listValidYmd(ano, if (mesPrimeiro) n[0] else n[1], if (mesPrimeiro) n[1] else n[0], hojeYmd)
        if (a > 0) return a
        return listValidYmd(ano, if (mesPrimeiro) n[1] else n[0], if (mesPrimeiro) n[0] else n[1], hojeYmd)
    }

    /** aaaammdd se a data existe e não passa de hoje (ano 0 = sem o ano: a mais recente que não passa de hoje); senão 0. */
    private fun listValidYmd(anoIn: Int, mes: Int, dia: Int, hojeYmd: Int): Int {
        if (mes !in 1..12 || dia !in 1..31) return 0
        var ano = anoIn
        if (ano == 0) {
            ano = hojeYmd / 10000
            if (ano * 10000 + mes * 100 + dia > hojeYmd) ano--
        }
        if (ano !in 2000..2100) return 0
        return try {
            val c = Calendar.getInstance()
            c.clear()
            c.isLenient = false
            c.set(ano, mes - 1, dia)
            c.timeInMillis   // 31/02 e parecidos dão erro aqui
            val ymd = ano * 10000 + mes * 100 + dia
            if (ymd > hojeYmd) 0 else ymd
        } catch (e: Exception) { 0 }
    }

    /** A ordem da data no celular: true = mês primeiro (m/d/a, como nos EUA). No Brasil é dia primeiro. */
    private fun listMonthFirst(): Boolean = try {
        val o = android.text.format.DateFormat.getDateFormatOrder(applicationContext)
        val iM = o.indexOf('M')
        val iD = o.indexOf('d')
        iM >= 0 && iD >= 0 && iM < iD
    } catch (e: Exception) { false }

    /** Toca na linha da conversa (a linha mesma ou, se ela não for tocável, o primeiro pedaço tocável dela). */
    private fun clickRow(row: AccessibilityNodeInfo): Boolean {
        return try {
            if (row.isClickable && row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            val q = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
            for (i in 0 until row.childCount) row.getChild(i)?.let { q.add(Pair(it, 1)) }
            while (q.isNotEmpty()) {
                val (n, d) = q.removeFirst()
                if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                if (d < 3) for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(Pair(it, d + 1)) }
            }
            false
        } catch (e: Exception) { false }
    }

    private fun listClick(node: AccessibilityNodeInfo, oQue: String): Boolean {
        val ok = clickWithAncestors(node)
        RunLog.add(applicationContext, (if (ok) "👆 Toque (lista): " else "⚠ Não consegui tocar (lista): ") + oQue)
        return ok
    }

    /** Resumo curto da tela para o registro (classes e ids, sem textos), quando a lista não é reconhecida. */
    private fun listDiag(root: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        while (q.isNotEmpty() && n < 25) {
            val node = q.removeFirst()
            n++
            val cls = (node.className?.toString() ?: "").substringAfterLast('.')
            val id = (node.viewIdResourceName ?: "").substringAfterLast('/')
            sb.append(cls).append(if (id.isNotEmpty()) "#$id" else "").append('(').append(node.childCount).append(") ")
            for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
        }
        return sb.toString().trim().take(600)
    }

    // ---------- Dentro da conversa (rodada pela lista) ----------

    /** Lê o topo da conversa: nome (id conversation_contact_name) e subtítulo. null = sem o id do nome. */
    private fun listHeader(root: AccessibilityNodeInfo): String? {
        var nome: String? = null
        var sub = ""
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 500) {
                val node = q.removeFirst()
                n++
                val id = node.viewIdResourceName ?: ""
                if (id.endsWith("/conversation_contact_name") && nome == null) {
                    nome = (node.text?.toString() ?: node.contentDescription?.toString() ?: "").trim()
                }
                if (id.endsWith("/conversation_contact_status") && sub.isEmpty()) sub = (node.text?.toString() ?: "").trim()
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
        listSub = sub
        return nome?.takeIf { it.isNotEmpty() }
    }

    private fun listSameName(a: String, b: String): Boolean {
        val x = norm(a).replace("…", "").replace("...", "").trim()
        val y = norm(b).replace("…", "").replace("...", "").trim()
        if (x.isEmpty() || y.isEmpty()) return false
        return x == y || x.startsWith(y) || y.startsWith(x)
    }

    /** A conversa aberta é a que foi tocada na lista? true/false; null = a tela não é uma conversa. */
    private fun listCheckChat(root: AccessibilityNodeInfo): Boolean? {
        val nome = listHeader(root)
        listTopo = nome ?: ""
        // "Avisos" de comunidade: a conversa abre com o nome da COMUNIDADE no topo, nunca "Avisos" (MOTO EDGE 16/12: cada uma
        // perdia 3 tentativas com "abriu outra conversa"). Aqui o app nunca escreve: só sai da comunidade (ou pula)
        if (listAvisos) return if (nome != null || estaNaConversa(root)) true else null
        if (nome != null) return listSameName(nome, listCurName)
        if (!estaNaConversa(root)) return null
        // sem o id do nome no topo: procura o nome esperado no alto da tela
        val altura = resources.displayMetrics.heightPixels
        val b = Rect()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 300) {
                val node = q.removeFirst()
                n++
                val t = node.text?.toString() ?: ""
                if (t.isNotBlank()) {
                    node.getBoundsInScreen(b)
                    if (b.top < altura * 0.2 && listSameName(t, listCurName)) return true
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
        return false
    }

    private val frasesSoAdmin = listOf(
        "so administradores", "only admins", "apenas administradores", "admins can send", "somente administradores", "admin only",
        "so adm", "only administrators", "somente admins", "apenas admins", "admins da comunidade", "administradores da comunidade",
        "community admins"
    )
    // comunidade desativada: embaixo da conversa (e na tela da comunidade) aparece "Esta comunidade foi desativada"
    private val frasesDesativada = listOf(
        "comunidade foi desativada", "comunidade desativada", "community has been deactivated", "community was deactivated",
        "community deactivated"
    )
    private val frasesForaDoGrupo = listOf(
        "nao e mais participante", "nao e mais um participante", "nao e mais membro", "nao e mais um membro", "nao faz mais parte",
        "ja nao e participante", "ja nao e membro", "nao participa mais", "nao esta mais no grupo", "no longer a participant",
        "no longer a member", "no longer in this group", "you're no longer", "you are no longer"
    )
    // o botão que o WhatsApp mostra embaixo da conversa de um grupo de que você já saiu
    private val txtExcluirNaConversa = setOf("excluir grupo", "apagar grupo", "delete group", "excluir", "apagar", "delete")
    // número que não está no WhatsApp: no lugar do campo de digitar, o convite (MOTO EDGE 17/12: "Convide essa pessoa para o
    // WhatsApp"; dava falha toda rodada). O dono pediu: apagar a conversa
    private val frasesSemWhatsApp = listOf(
        "convide essa pessoa para o whatsapp", "convide esta pessoa para o whatsapp", "convidar para o whatsapp",
        "nao esta no whatsapp", "nao usa o whatsapp", "invite this person to whatsapp", "invite to whatsapp", "isn't on whatsapp",
        "not on whatsapp"
    )

    /** O que aparece embaixo da conversa, fora das mensagens: avisos de "não dá para escrever", o botão de excluir e os textos. */
    private class Rodape(
        val fora: Boolean, val admin: Boolean, val excluir: AccessibilityNodeInfo?, val textos: List<String>, val desativada: Boolean,
        val adminCom: Boolean, val aviso: String, val semWhats: Boolean
    )

    private fun listBottom(root: AccessibilityNodeInfo): Rodape {
        val altura = resources.displayMetrics.heightPixels
        val b = Rect()
        var fora = false
        var admin = false
        var adminCom = false
        var desativada = false
        var semWhats = false
        var aviso = ""
        var excluir: AccessibilityNodeInfo? = null
        val textos = mutableListOf<String>()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 800) {
                val node = q.removeFirst()
                n++
                val cls = node.className?.toString() ?: ""
                if (cls.contains("RecyclerView") || cls.contains("ListView")) continue   // as mensagens da conversa não contam
                val tx = (node.text?.toString() ?: "").trim()
                val dx = (node.contentDescription?.toString() ?: "").trim()
                if (tx.isNotEmpty() || dx.isNotEmpty()) {
                    node.getBoundsInScreen(b)
                    if (b.top > altura * 0.55) {
                        val t = norm("$tx $dx").replace('’', '\'')
                        val f = frasesForaDoGrupo.any { t.contains(it) }
                        val a = frasesSoAdmin.any { t.contains(it) }
                        val d = frasesDesativada.any { t.contains(it) }
                        val w = frasesSemWhatsApp.any { t.contains(it) }
                        if (f) fora = true
                        if (w) semWhats = true
                        if (a) {
                            admin = true
                            // "Só administradores da COMUNIDADE podem enviar": são os Avisos de uma comunidade, mesmo que a linha da
                            // lista tenha o nome da comunidade (MOTO EDGE 17/12: ficava como pulada)
                            if (t.contains("comunidade") || t.contains("community")) adminCom = true
                        }
                        if (d) desativada = true
                        if ((f || a || d || w) && aviso.isEmpty()) aviso = tx.ifEmpty { dx }
                        if (excluir == null && (norm(tx) in txtExcluirNaConversa || norm(dx) in txtExcluirNaConversa)) excluir = node
                        // textos para o Registro (o campo de digitar fica de fora: pode ter um rascunho)
                        val mostra = tx.ifEmpty { dx }
                        if (!cls.contains("EditText") && textos.size < 5 && mostra !in textos) textos.add(mostra)
                    }
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
        return Rodape(fora, admin, excluir, textos, desativada, adminCom, aviso, semWhats)
    }

    /**
     * Dá para escrever nesta conversa? "admin" = só admin envia; "admin_com" = só os admins da comunidade (Avisos de uma
     * comunidade); "fora" = não é mais participante; "desativada" = comunidade desativada (não dá para escrever nem sair);
     * "sem_whats" = número que não está no WhatsApp (o convite no lugar do campo de digitar); "" = dá (ou ainda não sei). O aviso de
     * baixo fica em listAvisoRodape (para o Registro).
     */
    private fun listCantWrite(root: AccessibilityNodeInfo): String {
        val r = listBottom(root)
        safeRecycle(r.excluir)
        listAvisoRodape = r.aviso
        if (r.semWhats) {
            val campo = findChatInput(root)
            if (campo == null) return "sem_whats"
            safeRecycle(campo)
        }
        // botão de excluir embaixo e nenhum campo de digitar: grupo de que já saiu (o WhatsApp só deixa excluir depois de sair)
        if (r.fora || (r.excluir != null && findChatInput(root) == null)) return "fora"
        if (r.desativada) {
            val campo = findChatInput(root)
            if (campo == null) return "desativada"
            safeRecycle(campo)
        }
        if (r.admin) return if (r.adminCom) "admin_com" else "admin"
        val desligado = findDisabledInput(root)
        if (desligado != null) {
            safeRecycle(desligado)
            return "admin"
        }
        return ""
    }

    /** Conversa não reconhecida (sem campo de digitar e sem aviso conhecido): o Registro mostra o que havia embaixo dela. */
    private fun listLogUnknown() {
        val root = try { rootInActiveWindow } catch (e: Exception) { null } ?: return
        try {
            val topo = listHeader(root)
            val r = listBottom(root)
            safeRecycle(r.excluir)
            val baixo = if (r.textos.isEmpty()) "nenhum texto" else r.textos.joinToString(" | ") { "\"${it.take(40)}\"" }
            // só um botão embaixo (ex.: "OK" de uma janelinha): o texto da janelinha fica mais acima, vai junto
            val tela = if (r.textos.size <= 1) " · na tela: " + listScreenTexts() else ""
            RunLog.add(
                applicationContext,
                ("🔎 Não reconheci a conversa (" + (if (topo == null) "sem o nome no topo" else "sem campo de digitar") + "). Embaixo: " +
                    baixo.take(150) + tela).take(220)
            )
        } catch (e: Exception) { }
        safeRecycle(root)
    }

    /** Alguns textos da tela agora, curtos e sem o campo de digitar (para o Registro quando algo não aparece). */
    private fun listScreenTexts(): String {
        val root = try { rootInActiveWindow } catch (e: Exception) { null } ?: return "tela não lida"
        val out = mutableListOf<String>()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 300 && out.size < 6) {
                val node = q.removeFirst()
                n++
                val cls = node.className?.toString() ?: ""
                val t = (node.text?.toString() ?: "").trim().ifEmpty { (node.contentDescription?.toString() ?: "").trim() }
                if (t.isNotEmpty() && !cls.contains("EditText") && t.take(30) !in out) out.add(t.take(30))
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
        safeRecycle(root)
        return (if (out.isEmpty()) "nenhum texto" else out.joinToString(" | ") { "\"$it\"" }).take(150)
    }

    /** O que a conversa é, pelo subtítulo do topo: group, person, broadcast ou "" (sem certeza: olha a tela de dados). */
    private fun listKindBySub(sub: String): String {
        val t = norm(sub).trim()
        if (t.isEmpty()) return ""
        if (t.contains("dados do grupo") || t.contains("group info") || t.contains("info do grupo")) return "group"
        if (t.contains("dados do contato") || t.contains("contact info") || t.contains("info do contato") ||
            t.contains("dados da empresa") || t.contains("business info")
        ) return "person"
        if (t == "online" || t.startsWith("visto por ultimo") || t.startsWith("last seen") || t.startsWith("visto hoje") ||
            t.startsWith("visto ontem")
        ) return "person"
        if (t.contains("destinatario") || t.contains("recipient")) return "broadcast"
        // a lista de participantes ("Ana, Bruno, Você"): grupo
        val partes = t.split(",").map { it.trim() }
        if (partes.size >= 2 && partes.any { it == "voce" || it == "you" }) return "group"
        return ""
    }

    private fun listKindText(k: String): String = when (k) {
        "group" -> "grupo"
        "community" -> "comunidade"
        "person" -> "pessoa"
        "broadcast" -> "lista de transmissão"
        else -> "não reconheci o tipo"
    }

    /** Rodada pela lista: o que fazer na conversa que acabou de abrir ([attempt] = quantas vezes a tela já foi olhada). */
    private fun listAct(root: AccessibilityNodeInfo, attempt: Int = 1): String {
        val certo = listCheckChat(root)
        if (certo == null) {
            // não é uma conversa: a linha da COMUNIDADE abre a tela da comunidade (sem o nome no id do topo). A janelinha só com
            // OK espera a 2ª olhada (pode ser só a tela carregando)
            val com = comTipoTela(root)
            if (com == COM_TELA || com == COM_DESATIVADA || (com == COM_OK && attempt >= 2)) return comAgir(com)
            return "not_found"
        }
        if (!certo) {
            RunLog.add(
                applicationContext,
                ("⚠ Abriu outra conversa (não a \"${listCurName.take(40)}\"" +
                    (if (listTopo.isNotEmpty()) "; no topo: \"${listTopo.take(40)}\"" else "") + "): volto e procuro de novo").take(220)
            )
            return "retry_env"
        }
        if (listAvisos && !listAvisosDito) {
            listAvisosDito = true
            listKind = "community"
            RunLog.add(applicationContext, "🔎 Avisos da comunidade" + (if (listTopo.isNotEmpty()) " \"${listTopo.take(60)}\"" else ""))
        }
        val semEnvio = listCantWrite(root)
        if (semEnvio == "sem_whats") {
            // número que não está no WhatsApp: não dá para mandar nada e, sem apagar, dava falha toda rodada. O dono pediu (17/12):
            // apagar a conversa. Apaga pela LISTA (segura a linha > Apagar > confirmar), na volta para ela; no teste só diz
            val o = listOpts ?: return "error"
            RunLog.add(
                applicationContext,
                ("🔎 Este número não está no WhatsApp" + (if (listAvisoRodape.isNotEmpty()) " (\"${listAvisoRodape.take(70)}\")" else "") +
                    (if (o.test) "" else ": apago a conversa")).take(220)
            )
            if (o.test) return "t_delchat"
            listApagarConversa = true
            return "del_chat"
        }
        if (semEnvio.isNotEmpty()) {
            // não dá para escrever: grupo só de admin, avisos de comunidade, grupo de que já saiu ou comunidade desativada
            val o = listOpts ?: return "error"
            val porque = when (semEnvio) {
                "fora" -> "não é mais participante"
                "desativada" -> "comunidade desativada"
                "admin_com" -> "só os admins da comunidade enviam"
                else -> "só admin envia"
            }
            val aviso = if (listAvisoRodape.isNotEmpty()) ": \"${listAvisoRodape.take(70)}\"" else ""
            RunLog.add(applicationContext, "🔎 Não dá para escrever aqui ($porque$aviso)")
            if (!o.leave) return "admin_only"   // sair desligado (no teste também): só pula
            if (semEnvio == "fora") {
                // grupo de que já saiu: o WhatsApp mostra o botão de excluir na própria conversa; é só tocar nele e confirmar
                val bt = listBottom(root).excluir
                if (bt != null) {
                    if (o.test) {
                        safeRecycle(bt)
                        return "t_delete"
                    }
                    listTapDeleteChat(bt)
                    return "typing"
                }
            }
            if (semEnvio == "desativada") {
                // não dá para sair de comunidade desativada: arquiva (o dono apaga depois)
                listKind = "community"
                if (o.test) return "t_archive"
                listArquivar = true
                return "arch"
            }
            // Avisos (também os que aparecem na lista com o nome da comunidade): se não der para sair da comunidade, arquiva
            if (listAvisos || semEnvio == "admin_com") listArquivar = true
            listInfoStart(INFO_SAIR)
            return "typing"
        }
        if (findChatInput(root) == null) {
            // Avisos sem campo de digitar e sem aviso conhecido (só os admins escrevem): sai da comunidade pela tela de dados
            if (listAvisos && attempt >= 2) {
                val o = listOpts ?: return "error"
                RunLog.add(applicationContext, "🔎 Não dá para escrever nos Avisos")
                if (!o.leave) return "admin_only"
                listArquivar = true
                listInfoStart(INFO_SAIR)
                return "typing"
            }
            return "not_found"   // a conversa ainda está carregando
        }
        if (listAvisos) {
            // dá para escrever nos Avisos: você é admin da comunidade; o app não manda nada aqui nem sai dela
            RunLog.add(applicationContext, "⏭ Dá para escrever nestes Avisos (você deve ser admin da comunidade): pulei")
            return "skip_other"
        }
        if (listKind.isEmpty()) {
            val tipo = listKindBySub(listSub)
            if (tipo.isEmpty()) {
                listInfoStart(INFO_TIPO)
                return "typing"
            }
            listKind = tipo
            RunLog.add(applicationContext, "🔎 É ${listKindText(tipo)} (pelo topo da conversa)")
        }
        return listDecide(root)
    }

    /** Na conversa (já sabendo o que ela é e que dá para escrever): manda a mensagem, a pergunta ou pula. */
    private fun listDecide(root: AccessibilityNodeInfo): String {
        val o = listOpts ?: return "error"
        return when (listKind) {
            "group", "community" -> if (o.test) "t_send" else trySendMessage(root)
            "person" -> when {
                !o.persons || o.ask.isBlank() -> "skip_person"
                StorageManager.askedAt(applicationContext, RunRuntime.currentPkg, listCurName) > 0L -> {
                    RunLog.add(applicationContext, "⏭ Já mandei a pergunta para esta pessoa antes: pulei")
                    "skip_person"
                }
                o.test -> "t_ask"
                else -> {
                    messageToSend = o.ask   // a pergunta vai só como texto, sem foto
                    photoPlanned = false
                    trySendMessage(root)
                }
            }
            else -> "skip_other"
        }
    }

    /** Resultado de um passo que não veio do tryActOnScreen: igual ao que ele faria. */
    private fun listHandle(status: String) {
        when (status) {
            "typing" -> { }
            "not_found" -> scheduleCheck(2_000L, 3)
            else -> leaveChat(status)
        }
    }

    private val INFO_TIPO = 1   // dá para escrever: só descobrir se é grupo ou pessoa
    private val INFO_SAIR = 2   // não dá para escrever: ver se é comunidade e sair (no teste, só dizer)

    private class InfoSinais {
        var sairComunidade = false
        var sairGrupo = false
        var apagarGrupo = false
        var grupo = false
        var pessoa = false
        var transmissao = false
    }

    private var infoSinais = InfoSinais()

    private val txtSairComunidade = setOf("sair da comunidade", "exit community", "leave community")
    private val txtSairGrupo = setOf("sair do grupo", "exit group", "leave group")
    private val txtApagarGrupo = setOf("apagar grupo", "excluir grupo", "delete group")
    private val txtGrupo = setOf(
        "dados do grupo", "group info", "info do grupo", "adicionar participantes", "add participants", "convidar via link",
        "invite via link", "convidar por link", "permissoes do grupo", "group permissions", "descricao do grupo", "group description",
        "adicionar descricao do grupo", "add group description", "denunciar grupo", "report group"
    )
    private val txtPessoa = setOf(
        "dados do contato", "contact info", "info do contato", "dados da empresa", "business info", "conta comercial", "business account"
    )
    private val reMembros = Regex("""^(grupo\s*[·•.-]\s*|group\s*[·•.-]\s*)?[\d.,]+\s+(participantes?|membros?|participants?|members?)$""")
    private val reDestinatarios = Regex("""^\d+\s+(destinatarios?|recipients?)$""")

    /** Toca no topo da conversa para abrir a tela de dados (do grupo ou do contato). */
    private fun listInfoStart(objetivo: Int) {
        // limite para dados + sair + apagar (o de 20 s do setWaiting não dá)
        timeoutRunnable?.let { handler.removeCallbacks(it) }
        val limit = Runnable { if (isActive) safeFinish("retry_env") }
        timeoutRunnable = limit
        handler.postDelayed(limit, 90_000L)
        infoSinais = InfoSinais()
        setStep("abrindo os dados da conversa")
        val root = rootInActiveWindow
        val topo = if (root != null) listFindById(root, listOf("/conversation_contact", "/conversation_contact_name")) else null
        val ok = topo != null && clickWithAncestors(topo)
        safeRecycle(topo)
        safeRecycle(root)
        if (!ok) {
            RunLog.add(applicationContext, "⚠ Não consegui abrir os dados da conversa")
            safeFinish(if (objetivo == INFO_SAIR) "admin_only" else "skip_other")
            return
        }
        scheduleTyping(2_000L) { listInfoRead(objetivo, 0) }
    }

    private fun listFindById(root: AccessibilityNodeInfo, ids: List<String>): AccessibilityNodeInfo? {
        for (want in ids) {
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(root)
            var n = 0
            while (q.isNotEmpty() && n < 500) {
                val node = q.removeFirst()
                n++
                if ((node.viewIdResourceName ?: "").endsWith(want)) return node
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        }
        return null
    }

    /** Junta o que a tela de dados mostra (comparando o texto INTEIRO de cada pedaço: descrição de grupo não engana). */
    private fun listCollectInfo(root: AccessibilityNodeInfo, s: InfoSinais) {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 1500) {
                val node = q.removeFirst()
                n++
                for (bruto in listOf(node.text?.toString() ?: "", node.contentDescription?.toString() ?: "")) {
                    if (bruto.isBlank()) continue
                    val t = norm(bruto).replace(' ', ' ').trim()
                    when {
                        t in txtSairComunidade -> s.sairComunidade = true
                        t in txtSairGrupo -> s.sairGrupo = true
                        t in txtApagarGrupo -> s.apagarGrupo = true
                        t in txtGrupo || reMembros.matches(t) -> s.grupo = true
                        t in txtPessoa || t == "bloquear" || t == "block" || t.startsWith("bloquear ") || t.startsWith("block ") -> s.pessoa = true
                        t.contains("lista de transmissao") || t.contains("broadcast list") || reDestinatarios.matches(t) -> s.transmissao = true
                    }
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
    }

    /** Rola a tela de dados para baixo (as opções de sair ficam no fim). */
    private fun listScrollInfo(root: AccessibilityNodeInfo): Boolean {
        var best: AccessibilityNodeInfo? = null
        var bestArea = -1
        val b = Rect()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 600) {
                val node = q.removeFirst()
                n++
                if (node.isScrollable) {
                    node.getBoundsInScreen(b)
                    val area = b.width() * b.height()
                    if (area > bestArea) {
                        best = node
                        bestArea = area
                    }
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
            return best?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) ?: false
        } catch (e: Exception) {
            return false
        }
    }

    private fun listInfoRead(objetivo: Int, n: Int) {
        val root = rootInActiveWindow
        if (root == null || !isTargetRoot(root)) {
            safeRecycle(root)
            safeFinish("retry_env")
            return
        }
        listCollectInfo(root, infoSinais)
        val s = infoSinais
        val sabeSair = s.sairComunidade || s.sairGrupo || s.apagarGrupo
        // tipo: basta um sinal; sair: precisa achar a opção de sair (fica no fim da tela de dados)
        val falta = if (objetivo == INFO_TIPO) !(sabeSair || s.grupo || s.pessoa || s.transmissao) else !(sabeSair || s.pessoa || s.transmissao)
        if (falta && n < 10 && listScrollInfo(root)) {
            safeRecycle(root)
            scheduleTyping(800L) { listInfoRead(objetivo, n + 1) }
            return
        }
        safeRecycle(root)
        val tipo = when {
            s.transmissao -> "broadcast"
            s.sairComunidade -> "community"
            s.sairGrupo || s.apagarGrupo || s.grupo -> "group"
            s.pessoa -> "person"
            else -> ""
        }
        listKind = tipo
        // o aviso de baixo falava da comunidade, mas a tela de dados é de grupo: é um grupo (não arquiva por ser de comunidade)
        if (tipo == "group" && !listAvisos) listArquivar = false
        RunLog.add(
            applicationContext,
            if (tipo.isEmpty()) ("🔎 Não reconheci o tipo (pela tela de dados) · na tela: " + listScreenTexts()).take(220)
            else "🔎 É ${listKindText(tipo)} (pela tela de dados)"
        )
        if (objetivo == INFO_TIPO) {
            if (tipo == "" || tipo == "broadcast") {
                safeFinish("skip_other")
                return
            }
            // volta para a conversa e age nela
            performGlobalAction(GLOBAL_ACTION_BACK)
            scheduleTyping(1_500L) { listBackInChat(0) }
            return
        }
        val o = listOpts
        when {
            // Avisos de comunidade sem a opção de sair: no teste diz que arquivaria (de verdade, listReport arquiva)
            tipo == "" && listArquivar && o?.test == true -> safeFinish("t_archive")
            tipo != "community" && tipo != "group" -> safeFinish("skip_other")   // pessoa ou transmissão sem campo: não mexe
            o == null -> safeFinish("error")
            !o.leave -> safeFinish("admin_only")
            o.test -> safeFinish(
                when {
                    tipo == "community" -> "t_leavec"
                    s.apagarGrupo && !s.sairGrupo -> "t_delete"   // já tinha saído: só excluiria
                    else -> "t_leave"
                }
            )
            tipo == "community" -> comSairStart("tela de dados")
            s.sairGrupo -> listTapExit(false)
            s.apagarGrupo -> listTapDelete()   // já tinha saído: só apaga
            else -> {
                RunLog.add(applicationContext, "⚠ Não achei \"Sair do grupo\" na tela de dados")
                safeFinish("admin_only")
            }
        }
    }

    /** Voltou da tela de dados para a conversa: confere que é a mesma e age (envia, pergunta ou pula). */
    private fun listBackInChat(n: Int) {
        val root = rootInActiveWindow
        if (root == null || !isTargetRoot(root)) {
            safeRecycle(root)
            safeFinish("retry_env")
            return
        }
        val certo = listCheckChat(root)
        if (certo == null) {
            safeRecycle(root)
            if (n < 3) {
                if (n == 1) performGlobalAction(GLOBAL_ACTION_BACK)   // ainda na tela de dados
                scheduleTyping(1_200L) { listBackInChat(n + 1) }
                return
            }
            safeFinish("retry_env")
            return
        }
        if (!certo) {
            safeRecycle(root)
            RunLog.add(applicationContext, "⚠ Voltou para outra conversa: refaço")
            safeFinish("retry_env")
            return
        }
        val st = listDecide(root)
        safeRecycle(root)
        listHandle(st)
    }

    /** Acha um pedaço da tela pelo texto inteiro (sem acento, sem diferença de maiúsculas). */
    private fun listFindExact(root: AccessibilityNodeInfo, textos: Set<String>): AccessibilityNodeInfo? {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 1500) {
                val node = q.removeFirst()
                n++
                val t = norm(node.text?.toString() ?: "").trim()
                val d = norm(node.contentDescription?.toString() ?: "").trim()
                if (t in textos || d in textos) return node
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
        return null
    }

    private val CONF_SAIR = 1
    private val CONF_SAIR_COM = 2
    private val CONF_APAGAR = 3
    private val btSair = setOf(
        "sair", "exit", "leave", "sair do grupo", "exit group", "leave group", "sair da comunidade", "exit community", "leave community",
        "sair e apagar", "exit and delete"
    )
    private val btApagar = setOf("apagar", "excluir", "delete", "apagar grupo", "excluir grupo", "delete group", "apagar conversa", "delete chat")

    /** Toca em "Sair da comunidade" / "Sair do grupo" (a confirmação vem depois). */
    private fun listTapExit(comunidade: Boolean) {
        setStep(if (comunidade) "saindo da comunidade" else "saindo do grupo")
        val root = rootInActiveWindow
        val alvo = if (root != null) listFindExact(root, if (comunidade) txtSairComunidade else txtSairGrupo) else null
        val ok = alvo != null && clickWithAncestors(alvo)
        safeRecycle(alvo)
        safeRecycle(root)
        if (!ok) {
            RunLog.add(applicationContext, "⚠ Não consegui tocar em " + (if (comunidade) "Sair da comunidade" else "Sair do grupo"))
            safeFinish("admin_only")
            return
        }
        RunLog.add(applicationContext, "👆 Toque (lista): " + (if (comunidade) "Sair da comunidade" else "Sair do grupo"))
        scheduleTyping(1_500L) { listConfirm(if (comunidade) CONF_SAIR_COM else CONF_SAIR, 0) }
    }

    /** Toca em "Apagar grupo" na tela de dados (grupo de que já saiu). */
    private fun listTapDelete() {
        setStep("apagando o grupo")
        listSoApagar = true
        listDeleteBounds.set(0, 0, 0, 0)   // a opção da tela de dados não é botão: a busca da confirmação já não pega ela
        val root = rootInActiveWindow
        val alvo = if (root != null) listFindExact(root, txtApagarGrupo) else null
        val ok = alvo != null && clickWithAncestors(alvo)
        safeRecycle(alvo)
        safeRecycle(root)
        if (!ok) {
            RunLog.add(applicationContext, "⚠ Não consegui tocar em Apagar grupo")
            safeFinish("admin_only")
            return
        }
        RunLog.add(applicationContext, "👆 Toque (lista): Apagar grupo")
        scheduleTyping(1_500L) { listConfirm(CONF_APAGAR, 0) }
    }

    /** Grupo de que já saiu: toca no botão de excluir que aparece embaixo da própria conversa (a confirmação vem depois). */
    private fun listTapDeleteChat(bt: AccessibilityNodeInfo) {
        // limite para excluir e confirmar (o de 20 s do setWaiting já correu enquanto a conversa abria)
        timeoutRunnable?.let { handler.removeCallbacks(it) }
        val limit = Runnable { if (isActive) safeFinish("retry_env") }
        timeoutRunnable = limit
        handler.postDelayed(limit, 60_000L)
        setStep("excluindo o grupo")
        listSoApagar = true
        bt.getBoundsInScreen(listDeleteBounds)   // a confirmação é outro botão (com o mesmo texto, às vezes): este fica de fora
        val rotulo = (bt.text?.toString() ?: "").trim().ifEmpty { (bt.contentDescription?.toString() ?: "").trim() }.ifEmpty { "Excluir grupo" }
        val ok = clickWithAncestors(bt)
        safeRecycle(bt)
        if (!ok) {
            RunLog.add(applicationContext, "⚠ Não consegui tocar em ${rotulo.take(30)} (embaixo da conversa)")
            safeFinish("error")
            return
        }
        RunLog.add(applicationContext, "👆 Toque (lista): ${rotulo.take(30)} (embaixo da conversa)")
        scheduleTyping(1_500L) { listConfirm(CONF_APAGAR, 0) }
    }

    /**
     * O botão de confirmar da janelinha (Sair / Apagar): só botões, nunca a opção da tela de dados que está atrás. [evitar] = onde
     * estava o botão que abriu a janelinha (o de excluir embaixo da conversa tem o mesmo texto da confirmação).
     */
    private fun listFindDialogButton(textos: Set<String>, evitar: Rect? = null): AccessibilityNodeInfo? {
        val raizes = mutableListOf<AccessibilityNodeInfo>()
        try { rootInActiveWindow?.let { raizes.add(it) } } catch (e: Exception) { }
        try { windows?.forEach { w -> w.root?.let { raizes.add(it) } } } catch (e: Exception) { }
        val b = Rect()
        for (r in raizes) {
            if (!isTargetRoot(r)) continue
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(r)
            var n = 0
            while (q.isNotEmpty() && n < 600) {
                val node = q.removeFirst()
                n++
                val cls = node.className?.toString() ?: ""
                val id = node.viewIdResourceName ?: ""
                val t = norm(node.text?.toString() ?: "").trim()
                if ((cls.contains("Button") || id == "android:id/button1") && node.isEnabled && node.isVisibleToUser && t in textos) {
                    node.getBoundsInScreen(b)
                    val mesmo = evitar != null && b.left == evitar.left && b.top == evitar.top && b.right == evitar.right && b.bottom == evitar.bottom
                    if (!mesmo) return node
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        }
        return null
    }

    private fun listConfirm(tipo: Int, n: Int) {
        val evitar = if (tipo == CONF_APAGAR && listSoApagar && listDeleteBounds.width() > 0) listDeleteBounds else null
        val bt = listFindDialogButton(if (tipo == CONF_APAGAR) btApagar else btSair, evitar)
        // sem confirmar: sair não aconteceu (pula); apagar depois de sair: saiu, só a conversa ficou; só excluir: nada mudou (falha)
        val falhou = when {
            tipo != CONF_APAGAR -> "admin_only"
            listSoApagar -> "error"
            else -> "left_group"
        }
        if (bt == null) {
            if (n < 4) {
                scheduleTyping(800L) { listConfirm(tipo, n + 1) }
                return
            }
            RunLog.add(applicationContext, "⚠ Não achei o botão de confirmar (na tela: ${listScreenTexts()})")
            safeFinish(falhou)
            return
        }
        val ok = clickWithAncestors(bt)
        safeRecycle(bt)
        RunLog.add(applicationContext, if (ok) "👆 Toque (lista): confirmar" else "⚠ Não consegui tocar em confirmar")
        if (!ok) {
            safeFinish(falhou)
            return
        }
        when (tipo) {
            CONF_SAIR -> {
                setStep("apagando o grupo")
                scheduleTyping(2_500L) { listAfterExit(0) }
            }
            CONF_SAIR_COM -> scheduleTyping(2_500L) { listAfterExitCommunity(0) }
            else -> scheduleTyping(2_500L) { listAfterDelete(0) }
        }
    }

    /** Saiu do grupo: agora a tela de dados mostra "Apagar grupo" (no fim). Apaga para a conversa sumir da lista. */
    private fun listAfterExit(n: Int) {
        val root = rootInActiveWindow
        if (root == null || !isTargetRoot(root)) {
            safeRecycle(root)
            safeFinish("left_group")
            return
        }
        val apagar = listFindExact(root, txtApagarGrupo)
        if (apagar != null) {
            val ok = clickWithAncestors(apagar)
            safeRecycle(apagar)
            safeRecycle(root)
            if (ok) {
                RunLog.add(applicationContext, "👆 Toque (lista): Apagar grupo")
                scheduleTyping(1_500L) { listConfirm(CONF_APAGAR, 0) }
            } else {
                RunLog.add(applicationContext, "⚠ Saí do grupo, mas não consegui tocar em Apagar grupo")
                safeFinish("left_group")
            }
            return
        }
        if (n < 4) {
            listScrollInfo(root)
            safeRecycle(root)
            scheduleTyping(900L) { listAfterExit(n + 1) }
            return
        }
        val aindaDentro = listFindExact(root, txtSairGrupo)
        safeRecycle(root)
        if (aindaDentro != null) {
            safeRecycle(aindaDentro)
            RunLog.add(applicationContext, "⚠ A saída do grupo não se confirmou (Sair do grupo continua na tela)")
            safeFinish("admin_only")
            return
        }
        RunLog.add(applicationContext, "⚠ Saí do grupo, mas não achei Apagar grupo")
        safeFinish("left_group")
    }

    private fun listAfterExitCommunity(n: Int) {
        val root = rootInActiveWindow
        val ainda = if (root != null && isTargetRoot(root)) listFindExact(root, txtSairComunidade) else null
        safeRecycle(root)
        if (ainda != null) {
            safeRecycle(ainda)
            if (n < 2) {
                scheduleTyping(1_200L) { listAfterExitCommunity(n + 1) }
                return
            }
            RunLog.add(applicationContext, "⚠ A saída da comunidade não se confirmou")
            safeFinish("admin_only")
            return
        }
        safeFinish("left_community")
    }

    /** Depois de confirmar: confere que o grupo sumiu (a opção de apagar, ou o botão de excluir da conversa, não está mais na tela). */
    private fun listAfterDelete(n: Int) {
        val root = rootInActiveWindow
        var ainda: AccessibilityNodeInfo? = null
        if (root != null && isTargetRoot(root)) {
            ainda = listFindExact(root, txtApagarGrupo)
            // excluir pela própria conversa: o botão de baixo pode ser só "Excluir"
            if (ainda == null && listSoApagar && estaNaConversa(root)) ainda = listBottom(root).excluir
        }
        safeRecycle(root)
        if (ainda != null) {
            safeRecycle(ainda)
            if (n < 2) {
                scheduleTyping(1_200L) { listAfterDelete(n + 1) }
                return
            }
            if (listSoApagar) {
                RunLog.add(applicationContext, "⚠ O grupo não foi excluído (a opção de excluir continua na tela)")
                safeFinish("error")
                return
            }
            RunLog.add(applicationContext, "⚠ Saí do grupo, mas o Apagar grupo não se confirmou")
        }
        safeFinish(if (listSoApagar) "deleted_group" else "left_group")
    }

    // ---------------- Comunidades (rodada pela lista) ----------------
    // A comunidade aparece na lista de conversas de dois jeitos: a LINHA DA COMUNIDADE (sem data), que abre a tela da comunidade
    // (sem o nome no id do topo; embaixo "Adicionar grupo", ou o aviso "Uma pessoa que não está na sua lista de contatos..." com
    // "Sair da comunidade" e "OK"), e a linha "AVISOS" (o grupo de avisos), que abre uma conversa com o nome da comunidade no
    // topo. MOTO EDGE em 16/12: as duas davam falha e, com 5 seguidas, a rodada pausava. Como o dono sai: "Sair da comunidade"
    // (embaixo da tela da comunidade ou nos 3 pontinhos) > "Sair e apagar para mim" > "Apagar". Se ela continuar na lista (erro
    // do WhatsApp), ARQUIVA (ele apaga depois). Comunidade desativada (não dá para sair): arquiva também.

    private val COM_NAO = 0
    private val COM_TELA = 1         // tela da comunidade (ou o aviso com "Sair da comunidade")
    private val COM_DESATIVADA = 2   // comunidade desativada: não dá para sair
    private val COM_OK = 3           // só uma janelinha com OK, sem o nome no topo

    private val txtAvisos = setOf("avisos", "announcements", "anuncios", "comunicados")
    private val txtComunidadeTela = setOf(
        "adicionar grupo", "add group", "adicionar grupos", "add groups", "adicionar grupo existente", "add existing group",
        "dados da comunidade", "community info", "informacoes da comunidade", "configuracoes da comunidade", "community settings",
        "convidar membros", "invite members"
    )
    private val txtMaisOpcoes = setOf("mais opcoes", "more options")
    private val txtArquivar = setOf("arquivar", "archive", "arquivar conversa", "archive chat", "arquivar comunidade", "archive community")
    private val txtApagarConversa = setOf("apagar", "apagar conversa", "excluir", "excluir conversa", "delete", "delete chat")
    private val txtOk = setOf("ok", "entendi", "got it")
    private val btApagarCom = setOf(
        "apagar", "excluir", "delete", "apagar comunidade", "excluir comunidade", "delete community", "apagar conversa",
        "excluir conversa", "delete chat", "apagar grupo", "excluir grupo", "delete group"
    )

    private var comToques = 0        // botões tocados nas janelinhas depois de "Sair da comunidade"
    private var comOks = 0           // janelinhas "OK" tocadas nesta conversa
    private val comEvitar = Rect()   // onde estava o "Sair da comunidade" tocado (o botão de confirmar pode ter o mesmo texto)

    /** A linha da lista é a "Avisos" de uma comunidade? */
    private fun comEhAvisos(nome: String): Boolean = norm(nome).replace("…", "").trim() in txtAvisos

    /**
     * Que tela é esta (aberta pela lista e sem o nome no id do topo)? COM_TELA = tela da comunidade; COM_DESATIVADA = comunidade
     * desativada; COM_OK = só uma janelinha com OK; COM_NAO = nada disso. A tela principal (com as abas embaixo) nunca conta.
     */
    private fun comTipoTela(root: AccessibilityNodeInfo): Int {
        if (comTelaPrincipal(root)) return COM_NAO
        val campo = findChatInput(root)
        if (campo != null) {
            safeRecycle(campo)
            return COM_NAO
        }
        var sair = false
        var sinal = false
        var desativada = false
        var ok = false
        var textos = 0
        // dentro de listas só contam as opções da comunidade (uma mensagem "Esta comunidade foi desativada" numa lista não conta)
        val q = ArrayDeque<Pair<AccessibilityNodeInfo, Boolean>>()
        q.add(Pair(root, false))
        var n = 0
        try {
            while (q.isNotEmpty() && n < 1500) {
                val (node, naLista) = q.removeFirst()
                n++
                val cls = node.className?.toString() ?: ""
                val lista = naLista || cls.contains("RecyclerView") || cls.contains("ListView")
                val t = norm(node.text?.toString() ?: "").trim()
                val d = norm(node.contentDescription?.toString() ?: "").trim()
                if (t in txtSairComunidade || d in txtSairComunidade) sair = true
                if (t in txtComunidadeTela) sinal = true
                if (t.isNotEmpty() && !lista) {
                    textos++
                    if (frasesDesativada.any { t.contains(it) }) desativada = true
                    if (t in txtOk && node.isVisibleToUser) ok = true
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(Pair(it, lista)) }
            }
        } catch (e: Exception) { }
        return when {
            sair -> COM_TELA
            desativada -> COM_DESATIVADA
            sinal -> COM_TELA
            ok && textos <= 6 -> COM_OK
            else -> COM_NAO
        }
    }

    /** A tela principal do WhatsApp (as abas Conversas, Atualizações, Comunidades, Ligações à vista, fora das listas)? */
    private fun comTelaPrincipal(root: AccessibilityNodeInfo): Boolean {
        val abas = setOf(
            "conversas", "chats", "atualizacoes", "updates", "status", "comunidades", "communities", "ligacoes", "chamadas", "calls"
        )
        val achadas = HashSet<String>()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 800) {
                val node = q.removeFirst()
                n++
                val cls = node.className?.toString() ?: ""
                if (cls.contains("RecyclerView") || cls.contains("ListView")) continue
                val l = listLabel(node)
                if (l in abas) achadas.add(l)
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
        return achadas.size >= 3
    }

    /** A seta de voltar no alto da tela (fora das listas): telas de dentro (comunidade, dados, conversa) têm; a lista de conversas não. */
    private fun comTemVoltar(root: AccessibilityNodeInfo): Boolean {
        val setas = setOf("navegar para cima", "navigate up", "voltar", "back")
        val altura = resources.displayMetrics.heightPixels
        val b = Rect()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 300) {
                val node = q.removeFirst()
                n++
                val cls = node.className?.toString() ?: ""
                if (cls.contains("RecyclerView") || cls.contains("ListView")) continue
                if (norm(node.contentDescription?.toString() ?: "").trim() in setas && node.isVisibleToUser) {
                    node.getBoundsInScreen(b)
                    if (b.top < altura * 0.15) return true
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
        return false
    }

    /** Abriu uma tela de comunidade (não uma conversa): sai dela, arquiva ou toca no OK para ver o que há atrás. */
    private fun comAgir(tipo: Int): String {
        val o = listOpts ?: return "error"
        listKind = "community"
        when (tipo) {
            COM_TELA -> RunLog.add(applicationContext, "🔎 É comunidade (abriu a tela da comunidade)")
            COM_DESATIVADA -> RunLog.add(applicationContext, "🔎 Comunidade desativada (não dá para sair)")
            else -> RunLog.add(applicationContext, ("🔎 Abriu só um aviso com OK (na tela: " + listScreenTexts() + ")").take(220))
        }
        if (!o.leave) return "skip_other"
        if (o.test) return if (tipo == COM_TELA) "t_leavec" else "t_archive"
        listArquivar = true
        return when (tipo) {
            COM_TELA -> {
                comSairStart("tela da comunidade")
                "typing"
            }
            COM_DESATIVADA -> "arch"
            else -> if (comOks >= 1) "arch" else {   // o aviso voltou depois do OK: não insiste, arquiva
                comOks++
                comTocarOk()
                "typing"
            }
        }
    }

    /** Toca em OK na janelinha e olha de novo o que ficou na tela. */
    private fun comTocarOk() {
        val root = rootInActiveWindow
        val bt = if (root != null) comAcharTexto(listOf(root), txtOk, null) else null
        val ok = bt != null && clickWithAncestors(bt)
        safeRecycle(bt)
        safeRecycle(root)
        RunLog.add(applicationContext, if (ok) "👆 Toque (comunidade): OK" else "⚠ Não consegui tocar em OK")
        scheduleTyping(1_500L) { comDepoisOk() }
    }

    private fun comDepoisOk() {
        val root = rootInActiveWindow
        if (root == null || !isTargetRoot(root)) {
            safeRecycle(root)
            safeFinish("arch")
            return
        }
        val conversa = listCheckChat(root) != null
        val tipo = comTipoTela(root)
        safeRecycle(root)
        when {
            tipo == COM_TELA -> comSairStart("tela da comunidade, depois do OK")
            conversa -> {
                // atrás do aviso havia uma conversa: segue o caminho de sempre nela
                listArquivar = false
                scheduleCheck(300L, 2)
            }
            else -> safeFinish("arch")
        }
    }

    /** Sai da comunidade a partir da tela atual: tela da comunidade (opção de baixo ou 3 pontinhos) ou tela de dados. */
    private fun comSairStart(onde: String) {
        // prazo para sair + confirmar + apagar (o de 20 s do setWaiting não dá); estourou = arquiva
        timeoutRunnable?.let { handler.removeCallbacks(it) }
        val limit = Runnable { if (isActive) safeFinish("arch") }
        timeoutRunnable = limit
        handler.postDelayed(limit, 90_000L)
        listKind = "community"
        listArquivar = true
        comToques = 0
        comEvitar.set(0, 0, 0, 0)
        setStep("saindo da comunidade")
        comAcharSair(onde, 0)
    }

    /** Procura "Sair da comunidade" na tela; se não estiver, desce a tela (até 5 vezes) e, por fim, vai pelos 3 pontinhos. */
    private fun comAcharSair(onde: String, n: Int) {
        val root = rootInActiveWindow
        if (root == null || !isTargetRoot(root)) {
            safeRecycle(root)
            safeFinish("arch")
            return
        }
        val alvo = comAcharTexto(listOf(root), txtSairComunidade, null)
        if (alvo != null) {
            alvo.getBoundsInScreen(comEvitar)
            val ok = clickWithAncestors(alvo)
            safeRecycle(alvo)
            safeRecycle(root)
            if (!ok) {
                RunLog.add(applicationContext, "⚠ Não consegui tocar em Sair da comunidade ($onde)")
                safeFinish("arch")
                return
            }
            RunLog.add(applicationContext, "👆 Toque (comunidade): Sair da comunidade ($onde" + (if (n > 0) ", desci $n telas" else "") + ")")
            scheduleTyping(1_500L) { comDialogos(0) }
            return
        }
        if (n < 5 && listScrollInfo(root)) {
            safeRecycle(root)
            scheduleTyping(800L) { comAcharSair(onde, n + 1) }
            return
        }
        // não está na tela: 3 pontinhos (no alto) > Sair da comunidade
        val menu = comAcharTexto(listOf(root), txtMaisOpcoes, null, 0.25f)
        val ok = menu != null && clickWithAncestors(menu)
        safeRecycle(menu)
        safeRecycle(root)
        if (!ok) {
            RunLog.add(applicationContext, "⚠ Não achei Sair da comunidade nem os 3 pontinhos ($onde)")
            safeFinish("arch")
            return
        }
        RunLog.add(applicationContext, "👆 Toque (comunidade): 3 pontinhos")
        scheduleTyping(1_200L) { comNoMenu(0) }
    }

    /** Menu dos 3 pontinhos aberto: toca em "Sair da comunidade". */
    private fun comNoMenu(n: Int) {
        val alvo = comAcharTexto(comRaizes(), txtSairComunidade, null)
        if (alvo == null) {
            if (n < 3) {
                scheduleTyping(700L) { comNoMenu(n + 1) }
                return
            }
            RunLog.add(applicationContext, ("⚠ O menu dos 3 pontinhos não tem Sair da comunidade (na tela: " + listScreenTexts() + ")").take(220))
            performGlobalAction(GLOBAL_ACTION_BACK)   // fecha o menu
            scheduleTyping(800L) { safeFinish("arch") }
            return
        }
        alvo.getBoundsInScreen(comEvitar)
        val ok = clickWithAncestors(alvo)
        safeRecycle(alvo)
        if (!ok) {
            RunLog.add(applicationContext, "⚠ Não consegui tocar em Sair da comunidade (menu dos 3 pontinhos)")
            performGlobalAction(GLOBAL_ACTION_BACK)
            scheduleTyping(800L) { safeFinish("arch") }
            return
        }
        RunLog.add(applicationContext, "👆 Toque (comunidade): Sair da comunidade (menu dos 3 pontinhos)")
        scheduleTyping(1_500L) { comDialogos(0) }
    }

    /** Depois de "Sair da comunidade": toca nas janelinhas, uma por vez ("Sair e apagar para mim", "Apagar", "Sair", "OK"). */
    private fun comDialogos(n: Int) {
        val (bt, rotulo) = comEscolherBotao(comRaizes())
        if (bt != null && comToques < 6) {
            comToques++
            val ok = clickWithAncestors(bt)
            safeRecycle(bt)
            RunLog.add(applicationContext, (if (ok) "👆 Toque (comunidade): " else "⚠ Não consegui tocar (comunidade): ") + rotulo.take(40))
            scheduleTyping(1_500L) { comDialogos(0) }
            return
        }
        if (n < 2) {   // a janelinha pode demorar a aparecer
            scheduleTyping(900L) { comDialogos(n + 1) }
            return
        }
        comConferir(0)
    }

    /** Acabaram as janelinhas: saiu se "Sair da comunidade" não está mais na tela (o WhatsApp pode demorar a fechar a tela). */
    private fun comConferir(n: Int) {
        val root = rootInActiveWindow
        var ainda = false
        if (root != null && isTargetRoot(root)) {
            val s = comAcharTexto(listOf(root), txtSairComunidade, null)
            ainda = s != null
            safeRecycle(s)
        }
        safeRecycle(root)
        if (comToques == 0) {
            RunLog.add(applicationContext, ("⚠ Toquei em Sair da comunidade e nenhuma confirmação apareceu (na tela: " + listScreenTexts() + ")").take(220))
            safeFinish("arch")
            return
        }
        if (ainda) {
            if (n < 2) {
                scheduleTyping(1_200L) { comConferir(n + 1) }
                return
            }
            RunLog.add(applicationContext, "⚠ A saída da comunidade não se confirmou (Sair da comunidade continua na tela)")
            safeFinish("arch")
            return
        }
        safeFinish("left_community")
    }

    /** As janelas do WhatsApp na tela (o menu dos 3 pontinhos e as janelinhas de confirmar ficam em janelas separadas). */
    private fun comRaizes(): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        try { rootInActiveWindow?.let { out.add(it) } } catch (e: Exception) { }
        try { windows?.forEach { w -> w.root?.let { out.add(it) } } } catch (e: Exception) { }
        return out
    }

    private fun comMesmoLugar(a: Rect, b: Rect): Boolean = a.left == b.left && a.top == b.top && a.right == b.right && a.bottom == b.bottom

    /** O primeiro pedaço VISÍVEL com um destes textos (texto ou descrição inteiros, sem acento); [ateAltura] = só no alto da tela. */
    private fun comAcharTexto(
        raizes: List<AccessibilityNodeInfo>, textos: Set<String>, evitar: Rect?, ateAltura: Float = 1f
    ): AccessibilityNodeInfo? {
        val altura = resources.displayMetrics.heightPixels
        val b = Rect()
        for (r in raizes) {
            if (!isTargetRoot(r)) continue
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(r)
            var n = 0
            try {
                while (q.isNotEmpty() && n < 1500) {
                    val node = q.removeFirst()
                    n++
                    val t = norm(node.text?.toString() ?: "").trim()
                    val d = norm(node.contentDescription?.toString() ?: "").trim()
                    if ((t in textos || d in textos) && node.isVisibleToUser) {
                        node.getBoundsInScreen(b)
                        val mesmo = evitar != null && evitar.width() > 0 && comMesmoLugar(b, evitar)
                        if (!mesmo && (ateAltura >= 1f || b.top < altura * ateAltura)) return node
                    }
                    for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
                }
            } catch (e: Exception) { }
        }
        return null
    }

    /**
     * O botão das janelinhas a tocar agora, nesta ordem: "Sair e apagar para mim" > "Apagar para mim" > "Apagar" > "Sair" > "OK"
     * (este só depois de confirmar alguma coisa). Nunca Cancelar nem Denunciar; nunca o "Sair da comunidade" já tocado.
     */
    private fun comEscolherBotao(raizes: List<AccessibilityNodeInfo>): Pair<AccessibilityNodeInfo?, String> {
        var melhor: AccessibilityNodeInfo? = null
        var melhorP = 99
        var melhorBotao = false
        var melhorTop = -1
        var rotulo = ""
        val b = Rect()
        val altura = resources.displayMetrics.heightPixels
        for (r in raizes) {
            if (!isTargetRoot(r)) continue
            // a lista de conversas (de volta nela) nunca tem botão de janelinha: uma conversa chamada "OK" ou "Sair" não é tocada
            if (comTelaPrincipal(r)) continue
            // tela inteira (atrás das janelinhas): o que está dentro de listas (nomes de grupos) não conta
            r.getBoundsInScreen(b)
            val cheia = b.height() >= altura * 0.9
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(r)
            var n = 0
            try {
                while (q.isNotEmpty() && n < 800) {
                    val node = q.removeFirst()
                    n++
                    val cls = node.className?.toString() ?: ""
                    if (cheia && (cls.contains("RecyclerView") || cls.contains("ListView"))) continue
                    for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
                    val bruto = (node.text?.toString() ?: "").trim().ifEmpty { (node.contentDescription?.toString() ?: "").trim() }
                    if (bruto.isEmpty() || bruto.length > 40 || !node.isVisibleToUser || !node.isEnabled) continue
                    if (node.isCheckable && node.isChecked) continue   // caixinha já marcada
                    var p = comPrioridade(norm(bruto).trim())
                    if (p == 5 && comToques == 0) p = 0                  // "OK" só depois de confirmar alguma coisa
                    if (p == 0) continue
                    node.getBoundsInScreen(b)
                    if (comEvitar.width() > 0 && comMesmoLugar(b, comEvitar)) continue
                    val botao = cls.contains("Button") || (node.viewIdResourceName ?: "").startsWith("android:id/button")
                    if (p < melhorP || (p == melhorP && botao && !melhorBotao) || (p == melhorP && botao == melhorBotao && b.top > melhorTop)) {
                        melhor = node
                        melhorP = p
                        melhorBotao = botao
                        melhorTop = b.top
                        rotulo = bruto
                    }
                }
            } catch (e: Exception) { }
        }
        return Pair(melhor, rotulo)
    }

    /** 1 sair e apagar · 2 apagar para mim · 3 apagar · 4 sair · 5 OK · 0 nunca tocar. */
    private fun comPrioridade(t: String): Int {
        if (t.contains("denunciar") || t.contains("report") || t.contains("cancelar") || t.contains("cancel")) return 0
        return when {
            (t.contains("sair") && (t.contains("apagar") || t.contains("excluir"))) ||
                ((t.contains("exit") || t.contains("leave")) && t.contains("delete")) -> 1
            t == "apagar para mim" || t == "excluir para mim" || t == "delete for me" -> 2
            t in btApagarCom -> 3
            t in btSair || t in txtSairComunidade -> 4
            t in txtOk -> 5
            else -> 0
        }
    }

    // ---- Arquivar a comunidade (já de volta na lista de conversas) ----

    private var comAntes = 0   // quantas linhas "dela" havia na tela antes de arquivar (para conferir que uma sumiu)

    /**
     * As linhas da tela que podem ser a desta conversa: a mesma chave (nome + data, como estava na lista). Depois de SAIR (a
     * data pode mudar), também o mesmo nome inteiro, menos nos "Avisos" (o nome se repete) e nas fixadas. Nome parecido não vale:
     * na lista do MOTO EDGE havia uma comunidade e um grupo com o mesmo nome, e duas comunidades com nomes cortados iguais.
     */
    private fun comCandidatas(rows: List<ListRow>?, status: String): List<ListRow> =
        rows?.filter { r ->
            r.key == RunRuntime.currentLink ||
                (status == "left_community" && !listAvisos && !r.pinned && comMesmoNome(r.name, listCurName))
        } ?: emptyList()

    /** Das candidatas, a mais perto de onde estava a linha tocada; nos "Avisos" só a que ficou no mesmo lugar (sem certeza, nenhuma). */
    private fun comLinhaAlvo(cand: List<ListRow>): ListRow? {
        val alvo = cand.minByOrNull { Math.abs(it.top - listTocadaTop) } ?: return null
        if (listAvisos && (listTocadaTop < 0 || Math.abs(alvo.top - listTocadaTop) > 40)) return null
        return alvo
    }

    private fun comMesmoNome(a: String, b: String): Boolean {
        val x = norm(a).trim()
        return x.isNotEmpty() && x == norm(b).trim()
    }

    /** Segura a linha da comunidade na lista (seleciona) e toca em Arquivar. Fora da tela = sumiu da lista (ou mudou de lugar). */
    private fun comArquivarStart(status: String) {
        setStep("arquivando a comunidade")
        val root = rootInActiveWindow
        val chats = if (root != null && isTargetRoot(root)) listFindChats(root) else null
        val cand = comCandidatas(chats?.rows, status)
        comAntes = cand.size
        val alvo = comLinhaAlvo(cand)
        val row = if (chats != null && alvo != null) (try { chats.node.getChild(alvo.idx) } catch (e: Exception) { null }) else null
        safeRecycle(chats?.node)
        safeRecycle(root)
        if (row == null) {
            comArquivarFim(status, if (status == "left_community") null else "não achei a linha dela na lista")
            return
        }
        val ok = longClickRow(row)
        safeRecycle(row)
        if (!ok) {
            comArquivarFim(status, "não consegui segurar a linha dela")
            return
        }
        handler.postDelayed({ comArquivarToque(status, 0) }, 1_000L)
    }

    private fun comArquivarToque(status: String, n: Int) {
        val root = rootInActiveWindow
        val bt = if (root != null && isTargetRoot(root)) comAcharArquivar(root) else null
        safeRecycle(root)
        if (bt == null) {
            if (n < 2) {
                handler.postDelayed({ comArquivarToque(status, n + 1) }, 700L)
                return
            }
            comSairDaSelecao()
            comArquivarFim(status, "o botão Arquivar não apareceu")
            return
        }
        val ok = clickWithAncestors(bt)
        safeRecycle(bt)
        if (!ok) {
            comSairDaSelecao()
            comArquivarFim(status, "não consegui tocar em Arquivar")
            return
        }
        handler.postDelayed({ comArquivarConferir(status, 0) }, 1_500L)
    }

    private fun comArquivarConferir(status: String, n: Int) {
        val root = rootInActiveWindow
        var ainda = true          // ainda não deu para ver que ela sumiu
        var semLista = true       // não consegui ler a lista
        if (root != null && isTargetRoot(root) && !listSelectionMode(root) && !comBarraSelecao(root)) {
            val chats = listFindChats(root)
            if (chats != null) {
                semLista = false
                // arquivou = uma linha "dela" a menos na tela (a lista não rola: as outras ficam onde estavam)
                ainda = comCandidatas(chats.rows, status).size >= comAntes
            }
            safeRecycle(chats?.node)
        }
        safeRecycle(root)
        if (ainda && n < 2) {
            handler.postDelayed({ comArquivarConferir(status, n + 1) }, 1_000L)
            return
        }
        if (ainda) {
            comSairDaSelecao()
            comArquivarFim(status, if (semLista) "não consegui ler a lista depois de Arquivar" else "ela continuou na lista depois de Arquivar")
            return
        }
        RunLog.add(
            applicationContext,
            "📦 Arquivei " + (if (listAvisos) "os Avisos da comunidade" else "a comunidade") +
                (if (status == "left_community") " (continuou na lista depois de sair)" else " (não deu para sair)") +
                ": apague depois em Arquivadas"
        )
        // saiu e a linha ficou (erro do WhatsApp) = "left_archived": conta como saiu E como arquivada (para apagar em Arquivadas)
        listReport(if (status == "left_community") "left_archived" else "archived_community")
    }

    /** Não arquivou: diz por quê (se houver) e entrega o resultado (saiu = continua "saiu"; só arquivar = falha; pulada = pulada). */
    private fun comArquivarFim(status: String, problema: String?) {
        if (problema != null) RunLog.add(applicationContext, "⚠ Não consegui arquivar a comunidade ($problema)")
        listReport(comFalhaStatus(status))
    }

    /** "arch" que não se resolveu (não saiu nem arquivou) = falha, marcada como de comunidade (não conta para a pausa das 5). */
    private fun comFalhaStatus(status: String): String {
        if (status == "del_chat") {
            // número fora do WhatsApp que não chegou a ser apagado (não voltou para a lista): falha, mas a conversa foi reconhecida
            listApagarConversa = false
            RunLog.add(applicationContext, "⚠ Não apaguei a conversa do número fora do WhatsApp (não voltei para a lista de conversas)")
            RunRuntime.listComFalha = true
            return "error"
        }
        if (status != "arch") return status
        RunRuntime.listComFalha = true
        return "error"
    }

    /** Ficou com a linha selecionada (botões de arquivar no topo): Voltar tira a seleção. */
    private fun comSairDaSelecao() {
        val root = rootInActiveWindow ?: return
        val sel = isTargetRoot(root) && (listSelectionMode(root) || comBarraSelecao(root))
        safeRecycle(root)
        if (sel) performGlobalAction(GLOBAL_ACTION_BACK)
    }

    /** A barra de cima da linha selecionada, mesmo sem o botão Arquivar (Fixar, Silenciar...): a lista normal não tem estes. */
    private fun comBarraSelecao(root: AccessibilityNodeInfo): Boolean {
        val marcas = setOf(
            "fixar", "fixar conversa", "pin", "pin chat", "desafixar", "unpin", "silenciar", "silenciar notificacoes", "mute",
            "mute notifications"
        )
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 300) {
                val node = q.removeFirst()
                n++
                val cls = node.className?.toString() ?: ""
                if (cls.contains("RecyclerView") || cls.contains("ListView")) continue
                if (norm(node.contentDescription?.toString() ?: "").trim() in marcas) return true
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
        return false
    }

    /** O botão Arquivar da barra do topo (aparece com uma conversa selecionada). Nunca o Desarquivar. */
    private fun comAcharArquivar(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 400) {
                val node = q.removeFirst()
                n++
                val cls = node.className?.toString() ?: ""
                if (cls.contains("RecyclerView") || cls.contains("ListView")) continue
                val d = norm(node.contentDescription?.toString() ?: "").trim()
                val t = norm(node.text?.toString() ?: "").trim()
                if ((d in txtArquivar || t in txtArquivar) && node.isVisibleToUser) return node
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
        return null
    }

    // ---------------- Número que não está no WhatsApp: apaga a conversa pela lista (pedido do dono em 17/12) ----------------
    // Na conversa, o WhatsApp mostra "Convide essa pessoa para o WhatsApp" no lugar do campo de digitar. De volta na lista: segura
    // a linha dela (seleciona), toca em Apagar na barra de cima, confirma na janelinha ("Apagar conversa") e confere que a linha
    // sumiu. Se algo não aparecer: fecha a janelinha, tira a seleção e fica como falha (não conta para a pausa das 5).

    private val apagarBarra = Rect()   // onde estava o Apagar da barra de cima (a confirmação é OUTRO botão)

    private fun apagarStart() {
        setStep("apagando a conversa")
        val root = rootInActiveWindow
        val chats = if (root != null && isTargetRoot(root)) listFindChats(root) else null
        val cand = comCandidatas(chats?.rows, "del_chat")
        comAntes = cand.size
        val alvo = comLinhaAlvo(cand)
        val row = if (chats != null && alvo != null) (try { chats.node.getChild(alvo.idx) } catch (e: Exception) { null }) else null
        safeRecycle(chats?.node)
        safeRecycle(root)
        if (row == null) {
            apagarFim("não achei a linha dela na lista")
            return
        }
        val ok = longClickRow(row)
        safeRecycle(row)
        if (!ok) {
            apagarFim("não consegui segurar a linha dela")
            return
        }
        handler.postDelayed({ apagarToque(0) }, 1_000L)
    }

    private fun apagarToque(n: Int) {
        val root = rootInActiveWindow
        val bt = if (root != null && isTargetRoot(root)) apagarAcharBotao(root) else null
        safeRecycle(root)
        if (bt == null) {
            if (n < 2) {
                handler.postDelayed({ apagarToque(n + 1) }, 700L)
                return
            }
            apagarDesfazer(0) { apagarFim("o botão Apagar não apareceu") }
            return
        }
        bt.getBoundsInScreen(apagarBarra)
        val ok = clickWithAncestors(bt)
        safeRecycle(bt)
        if (!ok) {
            apagarDesfazer(0) { apagarFim("não consegui tocar em Apagar") }
            return
        }
        RunLog.add(applicationContext, "👆 Toque (lista): Apagar (com a conversa selecionada)")
        handler.postDelayed({ apagarConfirmar(0) }, 1_200L)
    }

    private fun apagarConfirmar(n: Int) {
        val bt = listFindDialogButton(btApagar, apagarBarra)
        if (bt == null) {
            if (n < 4) {
                handler.postDelayed({ apagarConfirmar(n + 1) }, 800L)
                return
            }
            val tela = listScreenTexts()
            apagarDesfazer(0) { apagarFim("não achei o botão de confirmar; na tela: $tela") }
            return
        }
        val ok = clickWithAncestors(bt)
        safeRecycle(bt)
        if (!ok) {
            apagarDesfazer(0) { apagarFim("não consegui tocar em confirmar") }
            return
        }
        RunLog.add(applicationContext, "👆 Toque (lista): confirmar (apagar a conversa)")
        handler.postDelayed({ apagarConferir(0) }, 1_500L)
    }

    /** Apagou = uma linha "dela" a menos na tela (a lista não rola: as outras ficam onde estavam). */
    private fun apagarConferir(n: Int) {
        val root = rootInActiveWindow
        var ainda = true          // ainda não deu para ver que ela sumiu
        var semLista = true       // não consegui ler a lista
        if (root != null && isTargetRoot(root) && !listSelectionMode(root) && !comBarraSelecao(root)) {
            val chats = listFindChats(root)
            if (chats != null) {
                semLista = false
                ainda = comCandidatas(chats.rows, "del_chat").size >= comAntes
            }
            safeRecycle(chats?.node)
        }
        safeRecycle(root)
        if (ainda && n < 2) {
            handler.postDelayed({ apagarConferir(n + 1) }, 1_000L)
            return
        }
        if (ainda) {
            apagarDesfazer(0) { apagarFim(if (semLista) "não consegui ler a lista depois de confirmar" else "ela continuou na lista depois de confirmar") }
            return
        }
        RunLog.add(applicationContext, "🗑️ Apaguei a conversa (o número não está no WhatsApp)")
        listReport("deleted_chat")
    }

    /**
     * Desiste de apagar: fecha a janelinha (se abriu) e tira a seleção da linha, até 2 toques em Voltar e só com o WhatsApp na
     * frente e fora da lista normal (Voltar na lista normal fecharia o WhatsApp). Depois segue com [depois].
     */
    private fun apagarDesfazer(n: Int, depois: () -> Unit) {
        val root = rootInActiveWindow
        var voltar = false
        if (root != null && isTargetRoot(root)) {
            if (listSelectionMode(root) || comBarraSelecao(root)) voltar = true   // a linha continua selecionada
            else {
                val chats = listFindChats(root)
                voltar = chats == null   // não é a lista: a janelinha de apagar na frente
                safeRecycle(chats?.node)
            }
        }
        safeRecycle(root)
        if (voltar && n < 2) {
            try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (e: Exception) { }
            handler.postDelayed({ apagarDesfazer(n + 1, depois) }, 800L)
            return
        }
        depois()
    }

    /** Não apagou: diz por quê e fica como falha (a conversa foi reconhecida: não conta para a pausa das 5). */
    private fun apagarFim(problema: String) {
        RunLog.add(applicationContext, ("⚠ Não consegui apagar a conversa ($problema)").take(220))
        RunRuntime.listComFalha = true
        listReport("error")
    }

    /** O Apagar da barra de cima (aparece com uma conversa selecionada). Nunca algo de dentro da lista. */
    private fun apagarAcharBotao(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        try {
            while (q.isNotEmpty() && n < 400) {
                val node = q.removeFirst()
                n++
                val cls = node.className?.toString() ?: ""
                if (cls.contains("RecyclerView") || cls.contains("ListView")) continue
                val d = norm(node.contentDescription?.toString() ?: "").trim()
                val t = norm(node.text?.toString() ?: "").trim()
                if ((d in txtApagarConversa || t in txtApagarConversa) && node.isVisibleToUser) return node
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        } catch (e: Exception) { }
        return null
    }

    /** Segura (toque longo) a linha da lista: nela ou num pedaço dela que aceite. */
    private fun longClickRow(row: AccessibilityNodeInfo): Boolean {
        return try {
            if (row.isLongClickable && row.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return true
            val q = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
            for (i in 0 until row.childCount) row.getChild(i)?.let { q.add(Pair(it, 1)) }
            while (q.isNotEmpty()) {
                val (n, d) = q.removeFirst()
                if (n.isLongClickable && n.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return true
                if (d < 3) for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(Pair(it, d + 1)) }
            }
            row.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        } catch (e: Exception) { false }
    }

    // --- Verificação de aprovação ---

    private fun tryCheckApproval(root: AccessibilityNodeInfo): String {
        return try {
            // Se achar campo de texto = foi aprovado
            val inputNode = findEditText(root)
            if (inputNode != null) {
                safeRecycle(inputNode)
                return "approved"
            }
            // Se mostrar cancelar pedido = ainda pendente
            for (t in listOf("cancelar pedido", "cancel request", "withdraw request")) {
                if (root.findAccessibilityNodeInfosByText(t).isNotEmpty()) return "still_pending"
            }
            // Qualquer outro caso = still_pending (seguro)
            "still_pending"
        } catch (e: Exception) {
            "still_pending"
        }
    }

    // --- Helpers ---

    private fun findDisabledInput(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return try {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                if (!node.isEnabled && node.className?.toString()?.contains("EditText") == true) {
                    queue.forEach { safeRecycle(it) }
                    return node
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
            }
            null
        } catch (e: Exception) { null }
    }

    // Sair do grupo: abre menu e clica em Sair
    var isSilentLeave = false

    fun setLeaveMode(leave: Boolean) {
        isSilentLeave = leave
    }

    private fun tryLeaveGroup(root: AccessibilityNodeInfo): String {
        return try {
            // Procura botão de menu (3 pontinhos)
            val menuKw = listOf("mais opcoes", "more options", "menu", "opcoes")
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var found = false
            while (queue.isNotEmpty() && !found) {
                val node = queue.removeFirst()
                val cd = (node.contentDescription?.toString() ?: "").lowercase()
                if (node.isClickable && menuKw.any { cd.contains(it) }) {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    queue.forEach { safeRecycle(it) }
                    found = true
                    break
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
            }
            if (!found) return "not_found"

            // Aguarda menu abrir e clica em Sair do grupo
            handler.postDelayed({
                try {
                    val root2 = rootInActiveWindow ?: return@postDelayed
                    for (t in listOf("sair do grupo", "exit group", "leave group")) {
                        val nodes = root2.findAccessibilityNodeInfosByText(t)
                        for (node in nodes) {
                            if (node.isClickable) {
                                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                safeRecycle(node)
                                // Confirmar saída
                                handler.postDelayed({
                                    try {
                                        val root3 = rootInActiveWindow ?: return@postDelayed
                                        for (t2 in listOf("sair", "exit", "leave", "confirmar", "ok")) {
                                            val nodes2 = root3.findAccessibilityNodeInfosByText(t2)
                                            for (n2 in nodes2) {
                                                if (n2.isClickable) {
                                                    n2.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                                    safeRecycle(n2)
                                                    break
                                                }
                                                safeRecycle(n2)
                                            }
                                        }
                                        safeRecycle(root3)
                                    } catch (e: Exception) {}
                                }, 1000L)
                                break
                            }
                            safeRecycle(node)
                        }
                    }
                    safeRecycle(root2)
                } catch (e: Exception) {}
            }, 1500L)

            "left_group"
        } catch (e: Exception) { "not_found" }
    }

    // Só vale o WhatsApp ESCOLHIDO para este processo (normal ou Business); sem escolha registrada, qualquer um dos dois
    private fun isTargetWhatsApp(pkg: String): Boolean {
        val want = RunRuntime.currentPkg
        return if (want.isNotEmpty()) pkg == want else (pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b")
    }

    private fun isTargetRoot(root: AccessibilityNodeInfo): Boolean = isTargetWhatsApp(root.packageName?.toString() ?: "")

    // O campo de digitar de um CHAT: EditText editável na parte de baixo da tela (ou com id "entry"); ignora a barra de pesquisa do topo
    // (o Escanear tem o seu próprio findComposer, que reconhece o campo pela dica "Mensagem")
    private fun findChatInput(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return try {
            val altura = resources.displayMetrics.heightPixels
            val b = Rect()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                if (node.isEditable && node.className?.toString()?.contains("EditText") == true) {
                    node.getBoundsInScreen(b)
                    val id = node.viewIdResourceName ?: ""
                    // dica do campo de chat ("Mensagem"/"Message"): outro jeito de reconhecer quando o campo cresce (mensagem longa)
                    val dica = if (Build.VERSION.SDK_INT >= 26) (node.hintText?.toString() ?: "") else ""
                    val rotulo = norm((node.text?.toString() ?: "") + " " + (node.contentDescription?.toString() ?: "") + " " + dica)
                    if (id.endsWith("/entry") || b.top > altura * 0.35 || rotulo.contains("mensagem") || rotulo.contains("message")) {
                        queue.forEach { safeRecycle(it) }
                        return node
                    }
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
            }
            null
        } catch (e: Exception) { null }
    }

    private fun findEditText(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return try {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                if (node.isEditable && node.className?.toString()?.contains("EditText") == true) {
                    queue.forEach { safeRecycle(it) }
                    return node
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
            }
            null
        } catch (e: Exception) { null }
    }

    private fun tryClickNode(node: AccessibilityNodeInfo): Boolean {
        return try {
            if (node.isClickable) {
                RunLog.add(applicationContext, "👆 Toque (entrada): ${describeNode(node)}")
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return true
            }
            val p = node.parent
            if (p?.isClickable == true) {
                RunLog.add(applicationContext, "👆 Toque (entrada): ${describeNode(p)}")
                p.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                safeRecycle(p)
                return true
            }
            false
        } catch (e: Exception) { false }
    }

    private fun safeRecycle(node: AccessibilityNodeInfo?) {
        try { node?.recycle() } catch (e: Exception) {}
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceInstance = null
        cancelAll()
    }
}
