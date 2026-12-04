package co.xendit.components.core

import android.content.Context
import co.xendit.components.core.model.EnumWithFallbackValueTypeAdapterFactory
import co.xendit.components.core.model.GlobalErrorHandler
import co.xendit.components.core.model.GlobalLoadingHandler
import co.xendit.components.core.model.SafeApiCall
import co.xendit.components.core.network.cookie.InMemoryCookieJar
import co.xendit.components.core.network.cookie.PublicSuffixDatabaseCompat
import co.xendit.components.core.network.interceptor.BaseUrlInterceptor
import co.xendit.components.core.network.interceptor.ErrorInterceptor
import co.xendit.components.core.network.interceptor.HeaderInterceptor
import co.xendit.components.core.network.provider.HeaderProvider
import co.xendit.components.data.model.FieldType
import co.xendit.components.data.model.PaymentInstructionTab
import co.xendit.components.data.model.PaymentInstructionTabDeserializer
import co.xendit.components.data.network.remote.session.XenditApi
import co.xendit.components.data.network.sessionupdate.OkHttpSessionStreamSource
import co.xendit.components.data.network.sessionupdate.SessionStreamSource
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonDeserializationContext
import com.google.gson.JsonDeserializer
import com.google.gson.JsonElement
import com.google.gson.Strictness
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.converter.scalars.ScalarsConverterFactory
import java.lang.reflect.Type
import java.util.concurrent.TimeUnit
import kotlin.isInitialized

internal object CoreSdkComponent {

  private lateinit var appContext: Context
  @Volatile private var baseUrl: String = "https://checkout-ui-gateway.xendit.co"
  @Volatile private var baseHttpUrl: HttpUrl = baseUrl.toHttpUrl()
  @Volatile private var retrofitInstance: Retrofit? = null
  @Volatile private var apiInstance: XenditApi? = null

  fun isInitialized() = ::appContext.isInitialized

  fun init(context: Context) {
    val resolvedContext = context.applicationContext ?: context
    if (!::appContext.isInitialized) {
      appContext = resolvedContext
    }
    PublicSuffixDatabaseCompat.ensureInitialized(resolvedContext)
  }

  fun setBaseUrl(url: String) {
    if (baseUrl == url) return
    baseUrl = url
    baseHttpUrl = baseUrl.toHttpUrl()
    retrofitInstance = null
    apiInstance = null
  }

  fun isProdLive(): Boolean {
    return baseHttpUrl.host == "checkout-ui-gateway.xendit.co"
  }

  val headerProvider: HeaderProvider by lazy { HeaderProvider() }
  val cookieJar: InMemoryCookieJar by lazy { InMemoryCookieJar() }
  val globalErrorHandler: GlobalErrorHandler by lazy { GlobalErrorHandler(appContext) }
  val globalLoadingHandler: GlobalLoadingHandler by lazy { GlobalLoadingHandler(appContext) }

  val gson: Gson by lazy {
    GsonBuilder()
      .setStrictness(Strictness.LENIENT)
      .registerTypeAdapter(FieldType::class.java, FieldTypeDeserializer())
      .registerTypeAdapter(PaymentInstructionTab::class.java, PaymentInstructionTabDeserializer())
      .registerTypeAdapterFactory(EnumWithFallbackValueTypeAdapterFactory)
      .create()
  }

  val okHttpClient: OkHttpClient by lazy {
    val headerInterceptor = HeaderInterceptor(headerProvider)
    val errorInterceptor = ErrorInterceptor(globalErrorHandler)
    val baseUrlInterceptor = BaseUrlInterceptor { baseHttpUrl }

    OkHttpClient.Builder()
      .apply {
        readTimeout(30, TimeUnit.SECONDS)
        connectTimeout(30, TimeUnit.SECONDS)
        writeTimeout(30, TimeUnit.SECONDS)
        cookieJar(cookieJar)
        addInterceptor(baseUrlInterceptor)
        addInterceptor(headerInterceptor)
        addInterceptor(errorInterceptor)
      }
      .build()
  }

  val okHttpTelemetry: OkHttpClient by lazy {
    val headerInterceptor = HeaderInterceptor(headerProvider)
    OkHttpClient.Builder()
      .apply {
        readTimeout(30, TimeUnit.SECONDS)
        connectTimeout(30, TimeUnit.SECONDS)
        writeTimeout(30, TimeUnit.SECONDS)
        addInterceptor(headerInterceptor)
      }
      .build()
  }

  val retrofit: Retrofit
    get() =
      retrofitInstance
        ?: synchronized(this) {
          retrofitInstance
            ?: Retrofit.Builder()
              .baseUrl(baseUrl)
              .client(okHttpClient)
              .addConverterFactory(GsonConverterFactory.create(gson))
              .addConverterFactory(ScalarsConverterFactory.create())
              .build()
              .also { retrofitInstance = it }
        }

  val xenditApi: XenditApi
    get() =
      apiInstance
        ?: synchronized(this) {
          apiInstance ?: retrofit.create(XenditApi::class.java).also { apiInstance = it }
        }

  val safeApiCall: SafeApiCall by lazy { SafeApiCall(globalLoadingHandler, globalErrorHandler) }

  val sessionStreamSource: SessionStreamSource by lazy {
    OkHttpSessionStreamSource(
      baseClientProvider = { okHttpClient },
      baseUrlProvider = { baseHttpUrl },
    )
  }
}

internal class FieldTypeDeserializer : JsonDeserializer<FieldType> {
  override fun deserialize(
    json: JsonElement,
    typeOfT: Type,
    context: JsonDeserializationContext
  ): FieldType {
    val jsonObject = json.asJsonObject
    val name = jsonObject.get("name")?.asString ?: "text"

    return when (name) {
      "credit_card_number" -> FieldType.CreditCardNumber()
      "credit_card_expiry" -> FieldType.CreditCardExpiry()
      "credit_card_cvn" -> FieldType.CreditCardCvn()
      "phone_number" -> FieldType.PhoneNumber()
      "email" -> FieldType.Email()
      "postal_code" -> FieldType.PostalCode()
      "country" -> FieldType.Country()
      "province" -> FieldType.Province()
      "installment_plan" -> FieldType.InstallmentPlan()
      "dropdown" -> context.deserialize(json, FieldType.Dropdown::class.java)
      else -> context.deserialize(json, FieldType.Text::class.java)
    }
  }
}
