package kr.jbscale.ci200weighbridge

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File

/**
 * v3.0.0 — CSV · 설정 JSON 백업 · 공유 글을 Android 공유 시트(KakaoTalk · SMS · Mail · 파일 앱)로 넘기는 도우미.
 *
 * 파일은 앱 **캐시 `exports/`** 에만 쓰고 [FileProvider] 로 읽기 권한만 건네 준다 —
 * 저장소 런타임 권한(READ/WRITE_EXTERNAL_STORAGE)이 필요 없다.
 */
object FileShareHelper {

    private const val EXPORT_DIR = "exports"

    /** AndroidManifest 의 FileProvider authorities (`${applicationId}.fileprovider`). */
    fun authority(context: Context): String = context.packageName + ".fileprovider"

    /**
     * 캐시 `exports/` 폴더에 UTF-8 텍스트 파일을 만든다. 이전에 만든 임시 파일은 지워 캐시가 쌓이지 않게 한다.
     * @throws Exception 폴더·파일을 만들지 못했을 때
     */
    fun writeText(context: Context, fileName: String, content: String): File {
        val dir = File(context.cacheDir, EXPORT_DIR)
        if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("내보내기 폴더를 만들지 못했습니다")
        val safeName = fileName.replace('/', '_').replace('\\', '_').replace("..", "_")
        try {
            dir.listFiles()?.forEach { f ->
                if (f.name != safeName) {
                    try {
                        f.delete()
                    } catch (e: Exception) {
                        // 정리 실패는 무시
                    }
                }
            }
        } catch (e: Exception) {
            // 정리 실패는 무시
        }
        val file = File(dir, safeName)
        file.writeText(content, Charsets.UTF_8)
        return file
    }

    /** 파일 하나를 공유 시트로 넘긴다. 공유 시트를 열지 못하면 false. */
    fun share(context: Context, file: File, mimeType: String, chooserTitle: String): Boolean {
        return try {
            val uri = FileProvider.getUriForFile(context, authority(context), file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri(file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, chooserTitle))
            true
        } catch (e: Exception) {
            false
        }
    }

    /** 글만 공유 시트로 넘긴다(기록 공유). */
    fun shareText(context: Context, text: String, chooserTitle: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            context.startActivity(Intent.createChooser(intent, chooserTitle))
            true
        } catch (e: Exception) {
            false
        }
    }
}
