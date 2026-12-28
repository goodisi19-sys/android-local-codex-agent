package io.localcodex.agent.github

import java.io.File
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest

/** Read-only public repository smoke. Production REST client + importer, no model/UI. */
object LiveGitHubSnapshot {
    private val repo=RepoRef("goodisi19-sys","android-local-codex-agent")
    private const val apiScope="/repos/goodisi19-sys/android-local-codex-agent/"
    private var stage="startup"
    private var status:Int?=null
    private fun env(name:String)=checkNotNull(System.getenv(name))
    private fun mark(label:String){stage=label;status=null}
    private fun blob(bytes:ByteArray)=MessageDigest.getInstance("SHA-1").run{
        update("blob ${bytes.size}\u0000".toByteArray(Charsets.UTF_8));digest(bytes).joinToString(""){"%02x".format(it)}
    }
    private fun safeReason(t:Throwable):String {
        val known=mapOf("Invalid GitHub token" to "invalid-token","Branch changed; obtain fresh preview" to "source-moved",
            "Branch changed while importing; obtain fresh preview" to "source-moved",
            "Incomplete or mismatched snapshot tree" to "tree-incomplete",
            "Snapshot blob identity mismatch" to "blob-mismatch",
            "No eligible regular files" to "no-eligible-files",
            "No reviewable text files" to "no-reviewable-files",
            "Snapshot file count or byte budget exceeded" to "snapshot-budget",
            "Snapshot tree exceeds bound" to "tree-budget")
        known[t.message]?.let{return it}
        return when(t){
            is javax.net.ssl.SSLException->"tls"
            is java.net.UnknownHostException->"dns"
            is java.net.SocketTimeoutException->"timeout"
            is java.io.IOException->"io"
            is IllegalArgumentException->"argument"
            is IllegalStateException->"state"
            else->"other"
        }
    }
    private class ReadGuard(private val token:String,private val real:GitHubTransport=UrlConnectionTransport()):GitHubTransport {
        var requests=0;private set
        override fun execute(request:GitHubRequest):GitHubResponse {
            status=null
            val u=URI(request.url)
            require(request.method=="GET" && request.body==null && u.scheme=="https" && u.host=="api.github.com" &&
                u.rawUserInfo==null && u.port in setOf(-1,443) && u.rawFragment==null && u.path.startsWith(apiScope) &&
                !request.url.contains(token) && request.headers["Authorization"]=="Bearer $token")
            require(u.path.startsWith(apiScope+"git/ref/heads/dev/github-snapshot-ci/") ||
                u.path.startsWith(apiScope+"git/commits/") || u.path.startsWith(apiScope+"git/trees/") ||
                u.path.startsWith(apiScope+"contents/"))
            require(requests<1100){"Snapshot CI request budget"}
            requests++
            return real.execute(request).also{status=it.status.takeIf{code->code in 100..599}}
        }
    }
    private fun selftest(){
        val fixture="test-local-only-value"
        var calls=0
        val fake=object:GitHubTransport{
            override fun execute(request:GitHubRequest):GitHubResponse {calls++;return GitHubResponse(200, emptyMap(),byteArrayOf())}
        }
        val guard=ReadGuard(fixture,fake)
        fun request(method:String,path:String)=GitHubRequest(method,"https://api.github.com$apiScope$path",mapOf("Authorization" to "Bearer $fixture"),null,1000,1000,1000)
        check(runCatching{guard.execute(request("PUT","contents/README.md"))}.isFailure)
        check(runCatching{guard.execute(request("POST","git/ref/heads/dev/github-snapshot-ci/fixture"))}.isFailure)
        check(runCatching{guard.execute(request("GET","git/ref/heads/main"))}.isFailure)
        check(runCatching{guard.execute(request("GET","actions/runs"))}.isFailure)
        check(calls==0)
        guard.execute(request("GET","git/ref/heads/dev/github-snapshot-ci/fixture"))
        check(calls==1)
        println("PASS read-only transport selftest (no network)")
    }
    @JvmStatic fun main(args:Array<String>){
        try {
            if(args.contentEquals(arrayOf("selftest"))){selftest();return}
            require(args.contentEquals(arrayOf("read")))
            require(env("GITHUB_REPOSITORY")=="${repo.owner}/${repo.name}" && env("GITHUB_EVENT_NAME")=="push")
            val source=env("GITHUB_REF_NAME").also{require(it.matches(Regex("dev/github-snapshot-ci/[A-Za-z0-9._-]{1,80}")))}
            require(env("GITHUB_REF")=="refs/heads/$source")
            val expected=env("GITHUB_SHA").also{require(it.matches(Regex("[0-9a-f]{40}")))}
            val token=env("LOCAL_CODEX_SNAPSHOT_TOKEN")
            GitHubTokenFormat.requireSafe(token)
            val guard=ReadGuard(token)
            val client=GitHubClient(GitHubTokenProvider{token},guard)
            val temp=Files.createTempDirectory("live-readonly-snapshot").toFile()
            try {
                val workspace=File(temp,"workspace").apply{check(mkdir())}
                val existing=File(workspace,"README.md").apply{writeText("Local unrelated fixture\n")}
                val originalLocal=existing.readBytes()
                mark("exact triggering ref and independent README blob identity")
                check(client.branchHeadSha(repo,source).sha==expected)
                val remote=client.file(repo,"README.md",expected)
                check(remote.path=="README.md" && remote.sha==blob(remote.bytes))
                println("PASS $stage")

                mark("prepare host preview without files; revoke; approve exact snapshot")
                val importer=SnapshotImporter(client,workspace)
                val rejected=importer.prepare(repo,source)
                check(rejected.headSha==expected && rejected.repo==repo && rejected.branch==source)
                check(!File(workspace,rejected.relativeDirectory).exists())
                importer.reject(rejected.token)
                check(runCatching{importer.confirm(rejected.token)}.isFailure)
                val p=importer.prepare(repo,source)
                check(p.headSha==expected && p.repo==repo && p.branch==source && p.plannedFiles>0)
                check(!File(workspace,p.relativeDirectory).exists())
                val first=importer.confirm(p.token)
                check(runCatching{importer.confirm(p.token)}.isFailure)
                check(first.relativeDirectory==p.relativeDirectory && first.headSha==expected && first.files>0)
                val before=File(workspace,first.relativeDirectory+"/README.md")
                check(before.isFile && before.readBytes().contentEquals(remote.bytes) && blob(before.readBytes())==remote.sha)
                check(existing.readBytes().contentEquals(originalLocal))
                check(temp.listFiles()!!.none{it.name.startsWith(".repo-stage-")})
                println("PASS $stage")

                mark("second immutable snapshot and persisted baseline comparison at same SHA")
                // Deliberate local fixture edit: previous user's bytes must survive update.
                before.appendText("\nLocal fixture edit; must be preserved.\n")
                val retained=before.readBytes()
                val restarted=SnapshotImporter(client,workspace)
                val update=restarted.prepare(repo,source,first.relativeDirectory)
                check(update.headSha==expected && update.comparison!=null)
                val second=restarted.confirm(update.token)
                check(second.relativeDirectory!=first.relativeDirectory && second.headSha==expected &&
                    second.files==first.files && second.bytes==first.bytes)
                check(second.comparison==SnapshotComparison(0,0,0,first.files))
                val current=File(workspace,second.relativeDirectory+"/README.md")
                check(current.readBytes().contentEquals(remote.bytes) && before.readBytes().contentEquals(retained))
                check(existing.readBytes().contentEquals(originalLocal))
                check(temp.listFiles()!!.none{it.name.startsWith(".repo-stage-")})
                check(client.branchHeadSha(repo,source).sha==expected)
                println("PASS $stage")
                println("VERIFIED LIVE READONLY SNAPSHOT")
            }finally{temp.deleteRecursively()}
        }catch(t:Throwable){
            System.err.println("FAILED safe stage: $stage; category=${safeReason(t)}; http=${status ?: "none"}")
            kotlin.system.exitProcess(1)
        }
    }
}
