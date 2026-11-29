package dev.nymph.auto.ui.sceneworkbench

import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import dev.nymph.auto.model.SceneDocument
import java.io.File

/**
 * Entry Activity for the rewritten Scene Workbench.
 * Hosts the unified Compose editor.
 *
 * Launch with:
 *   - EXTRA_ARTWORK_PATH (String) absolute path to full-res PNG/JPEG
 *   - EXTRA_SCENE_JSON (String, optional) existing SceneDocument serialization
 */
class SceneWorkbenchActivity : ComponentActivity() {

    private val viewModel by lazy { SceneWorkbenchViewModel() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val path = intent.getStringExtra(EXTRA_ARTWORK_PATH)
        if (path != null) {
            val file = File(path)
            if (file.exists()) {
                // Decode at full resolution — do NOT use inSampleSize / BitmapFactory.Options scaling
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
                    inScaled = false
                }
                val bmp = BitmapFactory.decodeFile(path, opts)
                if (bmp != null) {
                    viewModel.setArtwork(bmp, path)
                }
            }
        }

        // TODO: deserialize EXTRA_SCENE_JSON into SceneDocument when present
        // and call viewModel.loadDocument(...)

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF26A69A),
                    background = Color(0xFF0D0D12),
                    surface = Color(0xFF16161E)
                )
            ) {
                SceneWorkbenchScreen(
                    viewModel = viewModel,
                    onClose = { finish() },
                    onSave = { doc ->
                        // TODO: persist via existing ScriptStore / Scene persistence layer
                        // For now just finish; real integration wires to FloatingEditorService / Runner.
                        setResult(RESULT_OK)
                        finish()
                    }
                )
            }
        }
    }

    companion object {
        const val EXTRA_ARTWORK_PATH = "artwork_path"
        const val EXTRA_SCENE_JSON = "scene_json"
    }
}
