package com.nicitaacom.androidgsm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfUpdaterTest {
    private fun isTakenFromGithub(version: String, installed: String) =
        SelfUpdater.isNewerBuild(version, installed, isSameCountNewer = true)

    private fun isTakenFromVps(version: String, installed: String) =
        SelfUpdater.isNewerBuild(version, installed, isSameCountNewer = false)

    @Test
    fun aLaterDayOrCountIsNewer() {
        assertTrue(isTakenFromGithub("26-12-29-1.1c3", "26-12-23-1.7a4"))
        assertTrue(isTakenFromVps("26-12-29-10.1c3", "26-12-29-9.7a4"))
        assertTrue(isTakenFromVps("27-01-01-1.1c3", "26-12-31-14.7a4"))
    }

    @Test
    fun theSameOrAnOlderBuildIsNotNewer() {
        assertFalse(isTakenFromGithub("26-12-23-1.7a4", "26-12-23-1.7a4"))
        assertFalse(isTakenFromGithub("26-12-23-1.7a4", "26-12-29-1.1c3"))
        assertFalse(isTakenFromVps("26-12-23-1.7a4", "26-12-29-1.1c3"))
    }

    // both roads taking it = the phone swaps the 2 builds forever
    @Test
    fun theSameCountOfAnotherCommitComesFromGithubOnly() {
        assertTrue(isTakenFromGithub("26-12-29-1.1c3", "26-12-29-1.7a4"))
        assertFalse(isTakenFromVps("26-12-29-1.1c3", "26-12-29-1.7a4"))
    }

    @Test
    fun aNameOfAnotherShapeIsNeverInstalled() {
        assertFalse(isTakenFromGithub("latest", "26-12-23-1.7a4"))
        assertFalse(isTakenFromGithub("", "26-12-23-1.7a4"))
    }
}
