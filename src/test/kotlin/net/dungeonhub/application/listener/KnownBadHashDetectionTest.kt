package net.dungeonhub.application.listener

import net.dungeonhub.application.misc.DctHash
import net.dungeonhub.application.misc.DifferenceHash
import net.dungeonhub.application.misc.HashAlgorithm
import net.dungeonhub.application.misc.ImageHash
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class KnownBadHashDetectionTest {
    private val knownBadDHashes = listOf(
        "3c8028a155d90aa3371480dad18f92c5a5198c408b4e4d66410039a0c1488d98",
        "eaa5d999a739c9a12e87d716a2aaaa2bd8297a23b3ba6b225b79b369f2226325",
        "52e91d531cd0a6a529d8972bc2aa68c9daa111a337c0af1046e830c2e8948125",
        "96acc695941a834a25ed15ece9ad558d2d2fa94fdd4e994d59453dd5a9af88f5"
    )

    private val knownBadPHashes = listOf(
        "355ef7094ab14e3b6ae95ae40f1f91c69b66a5deb1e8c49fb290730946164a70",
        "99894f6786c71bc9e97ab198c32ce4124a6db4da3858cc34d7836a2d795934db",
        "c787e80cb82c03633cdecedc99f01773c2fe3dfc07e11b01e736c41ff4320702",
        "673393c869b37a7fcc2ec2688aad1fd01c48acb463de8cbeb494497e625d6128"
    )

    private val falsePositiveDHash = "a068a2a8a0540895570d08008020100030c040010805030c80826030b200a000"
    private val falsePositivePHash = "155a150b2a87ca25f40fd5278e6357d305e38ce303bf309e89b968dcea99a4f3"

    @Test
    fun `every known bad hash matches itself`() {
        for (hex in knownBadDHashes) {
            assertNotNull(AttachmentListener.findKnownBadMatch(ImageHash.fromHex(hex), DifferenceHash), "dHash $hex should match")
        }

        for (hex in knownBadPHashes) {
            assertNotNull(AttachmentListener.findKnownBadMatch(ImageHash.fromHex(hex), DctHash), "pHash $hex should match")
        }
    }

    @Test
    fun `slightly modified copies of known bad hashes still match`() {
        val nearMiss = "3c8028a155d90aa3371480dad18f92c5a5198c408b4e4d66410039a0c1b77267"

        val match = AttachmentListener.findKnownBadMatch(ImageHash.fromHex(nearMiss), DifferenceHash)

        assertNotNull(match)
        assertEquals(ImageHash.fromHex(knownBadDHashes.first()), match)
    }

    @Test
    fun `dissimilar hashes do not match`() {
        val farMiss = "3c8028a155d90aa3371480dad18f92c5a5198c408b4e4d664100395f3eb77267"

        assertNull(AttachmentListener.findKnownBadMatch(ImageHash.fromHex(farMiss), DifferenceHash))
    }

    @Test
    fun `false positive meme does not match any known bad hash`() {
        assertNull(AttachmentListener.findKnownBadMatch(ImageHash.fromHex(falsePositiveDHash), DifferenceHash))
        assertNull(AttachmentListener.findKnownBadMatch(ImageHash.fromHex(falsePositivePHash), DctHash))
    }

    @Test
    fun `hashes are only checked within their own variant`() {
        for (hex in knownBadDHashes) {
            assertNull(AttachmentListener.findKnownBadMatch(ImageHash.fromHex(hex), DctHash))
        }

        for (hex in knownBadPHashes) {
            assertNull(AttachmentListener.findKnownBadMatch(ImageHash.fromHex(hex), DifferenceHash))
        }
    }

    @Test
    fun `unknown algorithms have no known bad hashes`() {
        val unknownAlgorithm = HashAlgorithm { ImageHash.of(List(ImageHash.BIT_COUNT) { false }) }

        assertNull(AttachmentListener.findKnownBadMatch(ImageHash.fromHex(knownBadDHashes.first()), unknownAlgorithm))
    }
}
