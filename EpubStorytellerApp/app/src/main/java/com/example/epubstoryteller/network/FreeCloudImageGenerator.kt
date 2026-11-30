package com.example.epubstoryteller.network

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class GeneratedSceneResult(
    val bitmap: Bitmap,
    val providerUsed: String
)

class FreeCloudImageGenerator {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun generate(
        prompt: String,
        provider: String,
        pollinationsApiKey: String,
        cfAccountId: String,
        cfApiToken: String,
        referenceBitmap: Bitmap? = null,
        seed: Int,
        onStatus: (String) -> Unit
    ): GeneratedSceneResult = withContext(Dispatchers.IO) {
        val hasCloudflare = cfAccountId.isNotBlank() && cfApiToken.isNotBlank()
        val refTag = if (referenceBitmap != null) " • Ref" else ""
        when (provider) {
            "cloudflare" -> {
                if (!hasCloudflare) {
                    throw IllegalStateException("Configure Account ID e API Token da Cloudflare nas configurações.")
                }
                val bmp = fetchViaCloudflareFlux2Klein(prompt, cfAccountId, cfApiToken, referenceBitmap)
                GeneratedSceneResult(bmp, "Cloudflare FLUX.2-klein-4B$refTag")
            }
            "aihorde" -> {
                val bmp = fetchViaAiHorde(prompt, seed, onStatus)
                GeneratedSceneResult(bmp, "AI Horde")
            }
            "pollinations" -> {
                val bmp = fetchViaPollinations(prompt, pollinationsApiKey, seed)
                GeneratedSceneResult(bmp, "Pollinations.ai")
            }
            else -> {
                if (hasCloudflare) {
                    try {
                        val bmp = fetchViaCloudflareFlux2Klein(prompt, cfAccountId, cfApiToken, referenceBitmap)
                        return@withContext GeneratedSceneResult(bmp, "Cloudflare FLUX.2-klein-4B$refTag")
                    } catch (_: Exception) {
                        onStatus("⏳ Cloudflare ocupado; tentando Pollinations.ai...")
                    }
                }
                try {
                    val bmp = fetchViaPollinations(prompt, pollinationsApiKey, seed)
                    GeneratedSceneResult(bmp, "Pollinations.ai")
                } catch (_: Exception) {
                    onStatus("⏳ Pollinations ocupado; tentando AI Horde gratuito...")
                    val bmp = fetchViaAiHorde(prompt, seed, onStatus)
                    GeneratedSceneResult(bmp, "AI Horde")
                }
            }
        }
    }

    private fun fetchViaCloudflareFlux2Klein(
        prompt: String,
        accountId: String,
        apiToken: String,
        referenceBitmap: Bitmap?
    ): Bitmap {
        val cleanAccount = accountId.trim()
        val cleanToken = apiToken.trim()
        val url = "https://api.cloudflare.com/client/v4/accounts/$cleanAccount/ai/run/@cf/black-forest-labs/flux-2-klein-4b"

        val multipartBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("prompt", prompt)
            .addFormDataPart("width", "576")
            .addFormDataPart("height", "1024")

        if (referenceBitmap != null) {
            val scaledRef = Bitmap.createScaledBitmap(referenceBitmap, 288, 512, true)
            val baos = ByteArrayOutputStream()
            scaledRef.compress(Bitmap.CompressFormat.JPEG, 85, baos)
            val refBytes = baos.toByteArray()
            multipartBuilder.addFormDataPart(
                "input_image_0",
                "reference.jpg",
                refBytes.toRequestBody("image/jpeg".toMediaType())
            )
        }

        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $cleanToken")
            .post(multipartBuilder.build())
            .build()

        client.newCall(req).execute().use { resp ->
            val contentType = resp.header("Content-Type").orEmpty()
            val bytes = resp.body?.bytes() ?: throw IllegalStateException("Resposta vazia da Cloudflare")
            if (!resp.isSuccessful) {
                val errText = String(bytes, Charsets.UTF_8).take(180)
                throw IllegalStateException("Cloudflare HTTP ${resp.code}: $errText")
            }

            if (contentType.startsWith("image/", ignoreCase = true)) {
                return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: throw IllegalStateException("Imagem inválida da Cloudflare")
            }

            val json = JSONObject(String(bytes, Charsets.UTF_8))
            if (!json.optBoolean("success", true)) {
                throw IllegalStateException("Cloudflare retornou erro na geração")
            }
            val b64Image = json.optJSONObject("result")?.optString("image").orEmpty()
            if (b64Image.isBlank()) {
                throw IllegalStateException("Cloudflare não retornou imagem")
            }
            val decoded = Base64.decode(b64Image, Base64.DEFAULT)
            return BitmapFactory.decodeByteArray(decoded, 0, decoded.size)
                ?: throw IllegalStateException("Não foi possível decodificar imagem da Cloudflare")
        }
    }

    private fun fetchViaPollinations(prompt: String, apiKey: String, seed: Int): Bitmap {
        val encodedPrompt = URLEncoder.encode(prompt, "UTF-8").replace("+", "%20")
        val trimmedKey = apiKey.trim()
        val requestBuilder = Request.Builder()

        if (trimmedKey.length > 4) {
            val url = "https://gen.pollinations.ai/image/$encodedPrompt?model=flux&width=576&height=1024&seed=$seed&nologo=true"
            requestBuilder.url(url).addHeader("Authorization", "Bearer $trimmedKey")
        } else {
            val url = "https://image.pollinations.ai/prompt/$encodedPrompt?width=576&height=1024&nologo=true&seed=$seed"
            requestBuilder.url(url)
        }

        client.newCall(requestBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Pollinations HTTP ${resp.code}")
            }
            val bytes = resp.body?.bytes() ?: throw IllegalStateException("Resposta vazia")
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw IllegalStateException("Imagem inválida recebida de Pollinations")
        }
    }

    private suspend fun fetchViaAiHorde(
        prompt: String,
        seed: Int,
        onStatus: (String) -> Unit
    ): Bitmap {
        val paramsJson = JSONObject().apply {
            put("sampler_name", "k_euler_a")
            put("width", 512)
            put("height", 768)
            put("steps", 20)
            put("n", 1)
            put("seed", seed.toString())
        }
        val payload = JSONObject().apply {
            put("prompt", prompt)
            put("params", paramsJson)
            put("nsfw", false)
            put("censor_nsfw", true)
            put("r2", true)
        }

        val submitReq = Request.Builder()
            .url("https://aihorde.net/api/v2/generate/async")
            .addHeader("apikey", "0000000000")
            .addHeader("Client-Agent", "AI-Bookreader:1.0:android")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val jobId = client.newCall(submitReq).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("AI Horde HTTP ${resp.code}")
            val bodyStr = resp.body?.string().orEmpty()
            JSONObject(bodyStr).optString("id")
        }
        if (jobId.isBlank()) throw IllegalStateException("AI Horde não retornou ID da tarefa")

        var isDone = false
        var attempts = 0
        while (!isDone && attempts < 60) {
            attempts++
            delay(3000)
            val checkReq = Request.Builder()
                .url("https://aihorde.net/api/v2/generate/check/$jobId")
                .addHeader("Client-Agent", "AI-Bookreader:1.0:android")
                .build()

            val checkJson = client.newCall(checkReq).execute().use { resp ->
                if (!resp.isSuccessful) null
                else JSONObject(resp.body?.string().orEmpty())
            }
            if (checkJson != null) {
                if (checkJson.optBoolean("faulted", false)) {
                    throw IllegalStateException("AI Horde falhou ao gerar")
                }
                if (checkJson.optBoolean("done", false)) {
                    isDone = true
                } else {
                    val pos = checkJson.optInt("queue_position", 0)
                    val wait = checkJson.optInt("wait_time", 0)
                    val posText = if (pos > 0) "fila #$pos" else "processando"
                    val waitText = if (wait > 0) " (~${wait}s)" else ""
                    onStatus("⏳ AI Horde gratuito: $posText$waitText...")
                }
            }
        }

        val statusReq = Request.Builder()
            .url("https://aihorde.net/api/v2/generate/status/$jobId")
            .addHeader("Client-Agent", "AI-Bookreader:1.0:android")
            .build()

        val imgRef = client.newCall(statusReq).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("AI Horde status HTTP ${resp.code}")
            val json = JSONObject(resp.body?.string().orEmpty())
            val gens = json.optJSONArray("generations")
            if (gens == null || gens.length() == 0) {
                throw IllegalStateException("AI Horde não retornou imagem")
            }
            gens.getJSONObject(0).optString("img")
        }

        if (imgRef.isBlank()) throw IllegalStateException("AI Horde imagem vazia")

        val bytes = if (imgRef.startsWith("http")) {
            val imgReq = Request.Builder().url(imgRef).build()
            client.newCall(imgReq).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Erro ao baixar imagem HTTP ${resp.code}")
                resp.body?.bytes() ?: throw IllegalStateException("Imagem vazia")
            }
        } else {
            Base64.decode(imgRef, Base64.DEFAULT)
        }

        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalStateException("Não foi possível decodificar a imagem")
    }
}
