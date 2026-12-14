package com.sonique.spotify.auth

import com.sonique.spotify.SpotifyClient
import com.sonique.spotify.model.response.spotify.PersonalTokenResponse
import io.ktor.client.call.body
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

 
class SpotifyAuth(
    private val spotifyClient: SpotifyClient,
) {
    var totpSecret: Pair<Int, List<Int>>? = null

    suspend fun getTotpSecret(): Result<Boolean> =
        runCatching {
            val response = spotifyClient.getSpotifyLastestTotpSecret().body<Map<String, List<Int>>>()
            if (response.isNotEmpty()) {
                val latestDict = response.entries.last()
                val firstKey = latestDict.key.toInt()
                totpSecret = Pair(
                    firstKey,
                    latestDict.value
                )
                return@runCatching true
            } else false
        }

     
    suspend fun refreshToken(spDc: String): Result<PersonalTokenResponse> =
        runCatching {
            if (totpSecret == null) {
                 
                getTotpSecret().onSuccess {

                }.onFailure {

                }
            }
             
            val serverTimeResponse = spotifyClient.getSpotifyServerTime(spDc)
            val serverTimeJson = Json.parseToJsonElement(serverTimeResponse.body<String>()).jsonObject
            val serverTime =
                serverTimeJson["serverTime"]?.jsonPrimitive?.longOrNull
                    ?: throw Exception("Failed to get server time")

            val otpValue = SpotifyTotp.at(serverTime * 1000L, totpSecret ?: SpotifyTotp.TOTP_SECRET_V22)

            val sTime = "$serverTime"
            val cTime = "$serverTime"

             
            var response =
                try {
                    spotifyClient.getSpotifyAccessToken(
                        spdc = spDc,
                        otpValue = otpValue,
                        reason = "transport",
                        sTime = sTime,
                        cTime = cTime,
                        totpVersion = totpSecret?.first ?: SpotifyTotp.TOTP_SECRET_V22.first,
                    )
                } catch (e: Exception) {
                    com.sonique.logger.Logger.e("SpotifyAuth", "Operation failed", e)
                    null
                }

            var tokenData =
                try {
                    response?.body<PersonalTokenResponse>()
                } catch (e: Exception) {
                    com.sonique.logger.Logger.e("SpotifyAuth", "Operation failed", e)
                    null
                }

             
            if (tokenData?.accessToken.isNullOrEmpty()) {
                response =
                    spotifyClient.getSpotifyAccessToken(
                        spdc = spDc,
                        otpValue = otpValue,
                        reason = "init",
                        sTime = sTime,
                        cTime = cTime,
                        totpVersion = totpSecret?.first ?: SpotifyTotp.TOTP_SECRET_V22.first,
                    )
                tokenData = response.body<PersonalTokenResponse>()
            }

             
            if (tokenData?.accessToken.isNullOrEmpty()) {
                throw Exception("Unsuccessful token request")
            }

            tokenData!!
        }
}

