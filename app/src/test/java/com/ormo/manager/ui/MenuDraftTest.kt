package com.ormo.manager.ui

import com.ormo.manager.domain.MenuCategory
import com.ormo.manager.domain.MenuItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 메뉴 편집 패널의 버튼을 켜는 기준(바뀐 것이 있는지)과 옵션 연결 순서 */
class MenuDraftTest {

    private val latte = MenuItem(
        name = "카페라떼",
        price = 4_500,
        category = MenuCategory.COFFEE,
        description = "부드러운 우유와 에스프레소",
        optionGroups = listOf("HOT / ICE", "원두 선택"),
    )

    @Test
    fun openedMenu_hasNothingToSave() {
        assertFalse(latte.toDraft().differsFrom(latte))
        // 품절 여부는 이 패널에서 고치지 않는다.
        assertFalse(latte.toDraft().differsFrom(latte.copy(soldOut = true)))
    }

    @Test
    fun anyEditedField_isAChange() {
        val draft = latte.toDraft()
        val edits = listOf(
            draft.copy(name = "라떼"),
            draft.copy(price = "5000"),
            draft.copy(price = ""),
            draft.copy(description = ""),
            draft.copy(category = MenuCategory.DRINK),
            draft.copy(optionGroups = listOf("HOT / ICE")),
            draft.copy(visible = false),
            draft.copy(photo = "photo"),
        )

        edits.forEach { assertTrue(it.toString(), it.differsFrom(latte)) }
    }

    @Test
    fun surroundingSpaces_andRevertedEdits_areNotChanges() {
        val draft = latte.toDraft()

        assertFalse(draft.copy(name = " 카페라떼 ").differsFrom(latte))
        assertFalse(draft.copy(name = "라떼").copy(name = "카페라떼").differsFrom(latte))
    }

    @Test
    fun notYetAddedMenu_isAlwaysAChange() {
        assertTrue(latte.toDraft().differsFrom(null))
    }

    @Test
    fun linkedOptions_keepTheirOrder_andNewOnesGoLast() {
        val draft = listOf("HOT / ICE", "원두 선택", "사이즈")

        assertEquals(
            listOf("HOT / ICE", "사이즈", "우유 선택"),
            linkedOrder(stored = draft, draft = draft, chosen = listOf("우유 선택", "사이즈", "HOT / ICE")),
        )
        assertEquals(
            listOf("사이즈", "HOT / ICE"),
            linkedOrder(stored = null, draft = emptyList(), chosen = listOf("사이즈", "HOT / ICE")),
        )
    }

    @Test
    fun choosingTheSavedOptionsAgain_restoresTheSavedOrder() {
        val stored = listOf("HOT / ICE", "원두 선택", "사이즈")
        // "원두 선택"을 빼서 연결한 뒤 다시 골라 연결한다. 저장 전이라 바뀐 것이 없어야 한다.
        val removed = linkedOrder(stored, stored, listOf("HOT / ICE", "사이즈"))

        assertEquals(stored, linkedOrder(stored, removed, removed + "원두 선택"))
    }
}
