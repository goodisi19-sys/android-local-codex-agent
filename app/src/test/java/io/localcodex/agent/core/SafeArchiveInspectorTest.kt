package io.localcodex.agent.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SafeArchiveInspectorTest {
    private fun workspace(block:(File)->Unit) { val dir=Files.createTempDirectory("archive-inspect").toFile(); try { block(dir) } finally { dir.deleteRecursively() } }
    private fun zip(dir:File,name:String="fixture.zip",vararg entries:Pair<String,ByteArray>):File = File(dir,name).also{ f ->
        ZipOutputStream(f.outputStream()).use{ out -> entries.forEach{ (n,b)->out.putNextEntry(ZipEntry(n));out.write(b);out.closeEntry() } }
    }
    private fun inspect(dir:File,name:String="fixture.zip",kind:SafeArchiveInspector.Kind=SafeArchiveInspector.Kind.ZIP,digest:Boolean=false,limits:SafeArchiveInspector.Limits=SafeArchiveInspector.Limits())=
        SafeArchiveInspector(dir,limits).inspect(SafeArchiveInspector.Request(name,kind,digest))
    @Test fun genuineZipMetadataWithDigestNoExtraction()=workspace{ d ->
        zip(d,entries=arrayOf("dir/" to byteArrayOf(),"dir/a.txt" to "abc".toByteArray(),"other.txt" to "xyz".toByteArray()))
        val r=inspect(d,digest=true); assertTrue(r.output,r.ok); assertEquals(3,r.report!!.entries);assertEquals(6L,r.report!!.declaredExpandedBytes);assertEquals(64,r.report!!.sha256!!.length)
        assertFalse(File(d,"dir").exists());assertFalse(r.output.contains("dir/a.txt"));assertTrue(r.output.contains("NOT VERIFIED"))
    }
    @Test fun rejectsTraversalAndAbsoluteAndWindows()=workspace{d->
        for(n in listOf("../evil","/absolute","C:/drive","dir/../../evil","a\\b","a//b")){
            zip(d,entries=arrayOf(n to byteArrayOf(1))); assertEquals(n,SafeArchiveInspector.Error.UNSAFE_ENTRY,inspect(d).error)
        }; assertFalse(File(d,"evil").exists())
    }
    @Test fun rejectsCaseFoldDuplicateAndFileParent()=workspace{d->
        zip(d,entries=arrayOf("A.txt" to byteArrayOf(1),"a.txt" to byteArrayOf(2)));assertEquals(SafeArchiveInspector.Error.DUPLICATE_ENTRY,inspect(d).error)
        zip(d,entries=arrayOf("parent" to byteArrayOf(1),"parent/x" to byteArrayOf(2)));assertEquals(SafeArchiveInspector.Error.UNSAFE_ENTRY,inspect(d).error)
    }
    @Test fun rejectsRawExactDuplicateAndSymlink()=workspace{d->
        val f=zip(d,entries=arrayOf("a.txt" to byteArrayOf(1),"b.txt" to byteArrayOf(2)))
        val raw=f.readBytes(); val needle="b.txt".toByteArray(); for(i in 0..raw.size-needle.size) if(raw.copyOfRange(i,i+needle.size).contentEquals(needle))raw[i]='a'.code.toByte();f.writeBytes(raw)
        assertEquals(SafeArchiveInspector.Error.DUPLICATE_ENTRY,inspect(d).error)
        zip(d,entries=arrayOf("link" to "outside".toByteArray()));val b=f.readBytes();val p=(0..b.size-4).first{b[it]==0x50.toByte() && b[it+1]==0x4b.toByte() && b[it+2]==1.toByte() && b[it+3]==2.toByte()};b[p+5]=3;b[p+40]=0xff.toByte();b[p+41]=0xa1.toByte();f.writeBytes(b)
        assertEquals(SafeArchiveInspector.Error.SYMLINK_ENTRY,inspect(d).error)
    }
    @Test fun limitsDeclaredExpansionAndEntriesAndFileSize()=workspace{d->
        zip(d,entries=arrayOf("large" to ByteArray(100_000)));assertEquals(SafeArchiveInspector.Error.SUSPICIOUS_EXPANSION,inspect(d).error)
        zip(d,entries=arrayOf("large" to ByteArray(2048){it.toByte()}));assertEquals(SafeArchiveInspector.Error.SUSPICIOUS_EXPANSION,inspect(d,limits=SafeArchiveInspector.Limits(maxExpandedBytes=1024,maxEntryExpandedBytes=1024)).error)
        zip(d,entries=arrayOf("a" to byteArrayOf(1),"b" to byteArrayOf(2)));assertEquals(SafeArchiveInspector.Error.TOO_LARGE,inspect(d,limits=SafeArchiveInspector.Limits(maxEntries=1)).error)
        assertEquals(SafeArchiveInspector.Error.TOO_LARGE,inspect(d,limits=SafeArchiveInspector.Limits(maxFileBytes=22)).error)
    }
    @Test fun apkLikeMarkersOnlyAndInvalidFormat()=workspace{d->
        zip(d,"fake.apk","AndroidManifest.xml" to byteArrayOf(1),"classes.dex" to byteArrayOf(2),"META-INF/FAKE.SF" to byteArrayOf(3),"META-INF/FAKE.RSA" to byteArrayOf(4))
        val r=inspect(d,"fake.apk",SafeArchiveInspector.Kind.APK); assertTrue(r.output,r.ok);assertTrue(r.report!!.androidManifestPresent);assertTrue(r.report!!.classesDexPresent);assertTrue(r.report!!.legacySignatureMetadataPresent);assertTrue(r.output.contains("APK cryptographic signature: NOT VERIFIED"))
        zip(d,"bad.apk","notmanifest" to byteArrayOf(1));assertEquals(SafeArchiveInspector.Error.INVALID_FORMAT,inspect(d,"bad.apk",SafeArchiveInspector.Kind.APK).error)
        File(d,"fixture.zip").writeText("this is not a ZIP archive even if long enough");assertEquals(SafeArchiveInspector.Error.INVALID_FORMAT,inspect(d).error)
    }
    @Test fun rejectsLocalNameMismatchAndForgedSize()=workspace{d->
        val f=zip(d,entries=arrayOf("a.txt" to byteArrayOf(1)))
        var b=f.readBytes(); b[30]='z'.code.toByte();f.writeBytes(b);assertEquals(SafeArchiveInspector.Error.INVALID_FORMAT,inspect(d).error)
        zip(d,entries=arrayOf("a.txt" to byteArrayOf(1)));b=f.readBytes();val p=(0..b.size-4).first{b[it]==0x50.toByte() && b[it+1]==0x4b.toByte() && b[it+2]==1.toByte() && b[it+3]==2.toByte()}
        b[p+27]=0x70.toByte(); f.writeBytes(b);assertEquals(SafeArchiveInspector.Error.SUSPICIOUS_EXPANSION,inspect(d).error)
    }
    @Test fun typedDirectAndAgentDiagnosticsUseNoShell()=workspace{d->
        zip(d,"fixture.apk","AndroidManifest.xml" to byteArrayOf(1),"classes.dex" to byteArrayOf(2))
        val terminal=SafeTerminal(d,object:SafeTerminal.Runner{
            override fun run(argv:List<String>,cwd:File,input:ByteArray,timeoutMs:Long,cancelled:()->Boolean):SafeTerminal.ProcessResult=error("Archive must not invoke a process")
        })
        val direct=DirectReadTools.run("apkinfo fixture.apk",WorkspaceTools(d),terminal)!!
        assertTrue(direct.text,direct.success)
        assertTrue(direct.text.contains("APK cryptographic signature: NOT VERIFIED"))
        assertTrue(direct.text.contains("SHA-256:"))
        assertNull(DirectReadTools.recognize("apkinfo fixture.apk; rm x"))
        // Actual archive metadata arrives at the model as host data, not a command.
        var calls=0
        val loop=BoundedAgentLoop(ChatClient{msgs,_->
            calls++
            if(calls==1)ChatReply("""{"type":"tool","tool":"workspace.diagnostic","arguments":{"path":"fixture.apk","operation":"apkinfo"}}""",null)
            else {
                assertTrue(msgs.last().content.contains("APK cryptographic signature: NOT VERIFIED"))
                ChatReply("""{"type":"final","text":"Structure checked."}""",null)
            }
        },WorkspaceTools(d),terminal=terminal)
        assertEquals(AgentTurn.Kind.FINAL,loop.run("Check APK structure.").kind)
        assertEquals(2,calls)
    }
    @Test fun protectedWorkspaceAndCancellation()=workspace{d->
        zip(d,"secret.zip","a" to byteArrayOf(1));zip(d,"fixture.zip","a" to byteArrayOf(1))
        assertFalse(inspect(d,"../fixture.zip").ok);assertFalse(inspect(d,".env").ok);assertFalse(inspect(d,"secret.zip").ok)
        Files.createSymbolicLink(File(d,"link.zip").toPath(),File(d,"fixture.zip").toPath());assertFalse(inspect(d,"link.zip").ok)
        val result=SafeArchiveInspector(d).inspect(SafeArchiveInspector.Request("fixture.zip",SafeArchiveInspector.Kind.ZIP)){true}; assertEquals(SafeArchiveInspector.Error.CANCELLED,result.error)
    }
}
