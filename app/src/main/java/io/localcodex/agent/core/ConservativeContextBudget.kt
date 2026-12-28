package io.localcodex.agent.core

/** Optional capability of a runtime without an exact tokenizer. The value is context *tokens*,
 * but the byte policy deliberately does not pretend to measure tokens. Only read-only tool
 * payloads may be shortened; original user intent and host action receipts are never shortened. */
interface ConservativeContextClient : ChatClient { val conservativeContextTokens: Int }

internal object ConservativeContextBudget {
    private const val TEMPLATE_MARGIN = 32
    private const val MIN_COMPLETION = 64
    private const val NEXT_PLAN_RESERVE = 192
    private const val TEMPLATE_ESTIMATE = 96
    private const val PER_MESSAGE_ESTIMATE = 24
    const val OMITTED = "[Read-only output omitted; request a narrower range]"
    private const val TRUNCATED = "\n[Output truncated; request a narrower range]"
    fun byteSize(s: String) = s.toByteArray(Charsets.UTF_8).size

    /** Exact formatted string but conservative byte gate; not the number of tokens. */
    fun maxCompletionForFormattedPrompt(contextTokens: Int, formatted: String, requested: Int): Int {
        require(contextTokens > 0 && requested in 1..2048)
        val available = contextTokens - byteSize(formatted) - TEMPLATE_MARGIN
        if (available < MIN_COMPLETION) throw ContextBudgetException()
        return minOf(requested,available)
    }

    /** Estimate only, followed by the runtime's exact-format byte gate. Keep room for the next response. */
    fun toolMessage(messages: List<ChatMessage>, prefix: String, data: String, contextTokens: Int?): ChatMessage {
        if(contextTokens==null) return ChatMessage("user",prefix+data)
        val used = messages.sumOf { byteSize(it.content).toLong() + PER_MESSAGE_ESTIMATE }
        val headroom = (contextTokens - used - TEMPLATE_ESTIMATE - PER_MESSAGE_ESTIMATE - NEXT_PLAN_RESERVE - byteSize(prefix)).coerceAtLeast(0).toInt()
        val cap = minOf(headroom, if(contextTokens<=2048) 512 else 1400)
        val clipped = clip(data,cap)
        return ChatMessage("user",prefix+clipped,toolOutputPrefix=prefix)
    }
    fun clip(data:String,limitBytes:Int):String {
        require(limitBytes>=0)
        if(byteSize(data)<=limitBytes) return data
        if(limitBytes<byteSize(TRUNCATED)) return OMITTED // explicit marker, never silently hide data
        return utf8Prefix(data,limitBytes-byteSize(TRUNCATED))+TRUNCATED
    }
    fun utf8Prefix(data:String, limitBytes:Int):String {
        require(limitBytes>=0)
        var end=0; var bytes=0
        while(end<data.length) {
            val cp=data.codePointAt(end); val n=Character.charCount(cp)
            val next=byteSize(data.substring(end,end+n))
            if(bytes+next>limitBytes) break
            bytes+=next; end+=n
        }
        return data.substring(0,end)
    }
    /** Only explicitly marked host-read output; never infer provenance from user content. */
    fun omitReadOnlyOutputs(messages:MutableList<ChatMessage>):Boolean {
        var changed=false
        for(i in messages.indices){
            val old=messages[i]; val prefix=old.toolOutputPrefix ?: continue
            val shortened=prefix+OMITTED
            if(byteSize(shortened)<byteSize(old.content)) {
                messages[i]=old.copy(content=shortened); changed=true
            }
        }
        return changed
    }
}
