package dev.aiharness.toolchain

import android.content.*
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

class ArtifactProvider:ContentProvider(){
    override fun onCreate()=true
    override fun call(method:String,arg:String?,extras:android.os.Bundle?):android.os.Bundle?{
        context!!.enforceCallingPermission("com.jimes.aiharness.toolchain.ACCESS","Harness toolchain requires the release signature")
        if(method=="export_signing_keys")return SigningKeyExport.export(context!!)
        require(method=="connect"){"UNSUPPORTED_TOOLCHAIN_METHOD"}
        return android.os.Bundle().apply{putBinder("messenger",ToolchainEndpoint.messenger(context!!).binder)}
    }
    private fun file(uri:Uri):File{val parts=uri.pathSegments;require(parts.size==2 && Regex("[a-f0-9-]{36}").matches(parts[0]) && parts[1]=="app-signed.apk");return File(context!!.filesDir,"jobs/${parts[0]}/out/app-signed.apk").also{require(it.isFile)}}
    override fun openFile(uri:Uri,mode:String):ParcelFileDescriptor{require(mode=="r");return ParcelFileDescriptor.open(file(uri),ParcelFileDescriptor.MODE_READ_ONLY)}
    override fun getType(uri:Uri)="application/vnd.android.package-archive"
    override fun query(uri:Uri,projection:Array<out String>?,selection:String?,selectionArgs:Array<out String>?,sortOrder:String?):Cursor{val f=file(uri);return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE)).apply{addRow(arrayOf(f.name,f.length()))}}
    override fun insert(uri:Uri,values:ContentValues?):Uri?=throw UnsupportedOperationException()
    override fun delete(uri:Uri,selection:String?,selectionArgs:Array<out String>?)=throw UnsupportedOperationException()
    override fun update(uri:Uri,values:ContentValues?,selection:String?,selectionArgs:Array<out String>?)=throw UnsupportedOperationException()
}
