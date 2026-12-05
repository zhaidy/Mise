package com.personal.mise.data

import androidx.room.withTransaction
import com.personal.mise.ai.RecipeReview
import com.personal.mise.ai.StepTimes
import com.personal.mise.bowl.SauceBowlGenerator
import com.personal.mise.chat.ChatPlanInfo
import com.personal.mise.chat.ChatRecipeInfo
import com.personal.mise.image.ImageStore
import com.personal.mise.sync.SyncedPlanEntry
import com.personal.mise.sync.SyncedRecipe
import com.personal.mise.sync.TodayKeys
import com.personal.mise.util.DayText
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

data class IngredientDraft(
    val id: Long = 0,
    val name: String = "",
    val amountText: String = "",
    val kind: String = IngredientKind.MAIN,
)

data class StepDraft(
    val id: Long = 0,
    val text: String = "",
    val images: List<String> = emptyList(),
    val timerSeconds: Int? = null,
)

data class RecipeDraft(
    val id: Long = 0,
    val title: String = "",
    val coverImage: String? = null,
    val sourceUrl: String? = null,
    val servings: String? = null,
    /** 整道菜的千卡 */
    val calories: Int? = null,
    /** 大类，空表示未分类 */
    val category: String? = null,
    val subcategory: String? = null,
    val tags: List<String> = emptyList(),
    /** 翻译前的原文，没翻译过为空 */
    val original: RecipeText? = null,
    val ingredients: List<IngredientDraft> = emptyList(),
    val steps: List<StepDraft> = emptyList(),
)

private val RecipeDraft.cleanCategory: String? get() = category?.trim()?.takeIf { it.isNotEmpty() }

/** 没有大类时小类也不留 */
private val RecipeDraft.cleanSubcategory: String?
    get() = subcategory?.trim()?.takeIf { it.isNotEmpty() && cleanCategory != null }

/** 手动编辑后的调料碗 */
/** 某一刻菜谱的样子；manualBowls 为空表示调料碗是自动生成的 */
class RecipeSnapshot(val draft: RecipeDraft, val manualBowls: List<BowlEdit>?)

data class BowlEdit(
    val label: String,
    val stepId: Long?,
    val items: List<Pair<Long, String>>,
)

class RecipeRepository(
    private val db: MiseDatabase,
    private val images: ImageStore,
) {
    private val dao = db.recipeDao()
    private val cookLogDao = db.cookLogDao()
    private val planDao = db.mealPlanDao()
    private val chatDao = db.chatDao()

    /** 按菜名、分类、标签或用料搜，见 RecipeSearch */
    fun search(query: String): Flow<List<SearchHit>> =
        combine(dao.observeAll(), dao.observeIngredientNames()) { recipes, ingredients ->
            RecipeSearch.search(query, recipes, ingredients)
        }

    fun observeCategories(): Flow<List<CategoryNode>> = dao.observeCategoryCounts().map(Categories::tree)

    fun observeTags(): Flow<List<String>> = dao.observeTagStrings().map(Categories::tagsByUse)

    fun observeFull(id: Long): Flow<RecipeFull?> = combine(
        dao.observe(id),
        dao.observeIngredients(id),
        dao.observeSteps(id),
        dao.observeBowls(id),
        dao.observeBowlItems(id),
    ) { recipe, ingredients, steps, bowls, items ->
        recipe?.let { r ->
            RecipeFull(r, ingredients, steps, bowls.map { b -> BowlFull(b, items.filter { it.bowlId == b.id }) })
        }
    }

    suspend fun loadFull(id: Long): RecipeFull? {
        val recipe = dao.get(id) ?: return null
        val items = dao.getBowlItems(id)
        return RecipeFull(
            recipe,
            dao.getIngredients(id),
            dao.getSteps(id),
            dao.getBowls(id).map { b -> BowlFull(b, items.filter { it.bowlId == b.id }) },
        )
    }

    suspend fun loadDraft(id: Long): RecipeDraft? {
        val full = loadFull(id) ?: return null
        return RecipeDraft(
            id = full.recipe.id,
            title = full.recipe.title,
            coverImage = full.recipe.coverImage,
            sourceUrl = full.recipe.sourceUrl,
            servings = full.recipe.servings,
            calories = full.recipe.calories,
            category = full.recipe.category,
            subcategory = full.recipe.subcategory,
            tags = full.recipe.tagList,
            original = RecipeText.fromJson(full.recipe.original),
            ingredients = full.ingredients.map { IngredientDraft(it.id, it.name, it.amountText, it.kind) },
            steps = full.steps.map { StepDraft(it.id, it.text, it.images, it.timerSeconds) },
        )
    }

    /**
     * 保存菜谱，返回 id。没手动调整过调料碗的菜谱会重新自动生成调料碗。
     * 不再用到的图片会删掉，[keepImages] 里的除外（撤销时还要用）。
     * [mergedSteps] 是编辑时并掉的步骤（原来的编号 → 并进去的那步），手动调过的调料碗跟着挪过去。
     */
    suspend fun save(draft: RecipeDraft, keepImages: Set<String> = emptySet(), mergedSteps: Map<Long, Long> = emptyMap()): Long {
        val oldImages = if (draft.id != 0L) imagesOf(draft.id) else emptySet()
        val id = db.withTransaction {
            val recipeId = if (draft.id == 0L) {
                dao.insert(
                    Recipe(
                        title = draft.title.trim(),
                        coverImage = draft.coverImage,
                        sourceUrl = draft.sourceUrl,
                        servings = draft.servings?.takeIf { it.isNotBlank() },
                        calories = draft.calories,
                        category = draft.cleanCategory,
                        subcategory = draft.cleanSubcategory,
                        tags = RecipeTags.format(draft.tags),
                        original = draft.original?.toJson()?.toString(),
                    )
                )
            } else {
                val existing = requireNotNull(dao.get(draft.id)) { "菜谱不存在" }
                dao.update(
                    existing.copy(
                        title = draft.title.trim(),
                        coverImage = draft.coverImage,
                        sourceUrl = draft.sourceUrl,
                        servings = draft.servings?.takeIf { it.isNotBlank() },
                        calories = draft.calories,
                        category = draft.cleanCategory,
                        subcategory = draft.cleanSubcategory,
                        tags = RecipeTags.format(draft.tags),
                        original = draft.original?.toJson()?.toString(),
                        updatedAt = System.currentTimeMillis(),
                    )
                )
                draft.id
            }

            val oldAmounts = dao.getIngredients(recipeId).associate { it.id to it.amountText }
            val keepIngredients = draft.ingredients
                .filter { it.name.isNotBlank() }
                .mapIndexed { index, d ->
                    val row = Ingredient(d.id, recipeId, d.name.trim(), d.amountText.trim(), d.kind, index)
                    if (d.id == 0L) dao.insertIngredient(row) else { dao.upsertIngredient(row); d.id }
                }
            dao.deleteIngredientsExcept(recipeId, keepIngredients)

            val keepSteps = draft.steps
                .filter { it.text.isNotBlank() || it.images.isNotEmpty() }
                .mapIndexed { index, d ->
                    val row = Step(d.id, recipeId, index, d.text.trim(), d.images, d.timerSeconds)
                    if (d.id == 0L) dao.insertStep(row) else { dao.upsertStep(row); d.id }
                }
            mergedSteps.forEach { (from, into) -> if (into in keepSteps) dao.moveBowlsToStep(recipeId, from, into) }
            dao.deleteStepsExcept(recipeId, keepSteps)

            if (dao.get(recipeId)?.bowlsManual != true) {
                generateBowls(recipeId)
            } else {
                // 手动调过的调料碗不重新生成，用量跟着用料改
                draft.ingredients.filter { it.id != 0L && it.name.isNotBlank() }.forEach { d ->
                    val before = oldAmounts[d.id] ?: return@forEach
                    val after = d.amountText.trim()
                    if (before != after) dao.updateBowlItemAmount(d.id, before, after)
                }
            }
            recipeId
        }
        val newImages = imagesOf(id)
        (oldImages - newImages - keepImages).forEach { images.delete(it) }
        return id
    }

    /** 菜谱现在的样子，撤销用；调料碗只在手动调整过时记下来，没调整过的保存时会自动重新生成 */
    suspend fun snapshot(id: Long): RecipeSnapshot? {
        val draft = loadDraft(id) ?: return null
        val manualBowls = if (dao.get(id)?.bowlsManual == true) {
            loadFull(id)?.bowls?.map { b -> BowlEdit(b.bowl.label, b.bowl.stepId, b.items.map { it.ingredientId to it.amountText }) }
        } else null
        return RecipeSnapshot(draft, manualBowls)
    }

    /** 恢复到 [snapshot] 时的样子；中间删掉的用料、步骤按原来的编号加回去，调料碗才对得上 */
    suspend fun restore(snapshot: RecipeSnapshot) {
        save(snapshot.draft, keepImages = snapshot.draft.steps.flatMap { it.images }.toSet())
        snapshot.manualBowls?.let { saveBowls(snapshot.draft.id, it) }
    }

    /** 删掉这道菜已经不用的图片（[paths] 之中的） */
    suspend fun deleteUnusedImages(id: Long, paths: Set<String>) {
        (paths - imagesOf(id)).forEach { images.delete(it) }
    }

    suspend fun delete(id: Long) {
        val paths = imagesOf(id)
        val uid = dao.get(id)?.uid
        db.withTransaction {
            // 这道菜的「问问 AI」对话只在这台手机上，跟着删掉
            uid?.let { chatDao.clear(it) }
            dao.deleteBowls(id)
            dao.deleteIngredients(id)
            dao.deleteSteps(id)
            dao.markDeleted(id, System.currentTimeMillis())
        }
        paths.forEach { images.delete(it) }
    }

    // 分类和标签

    /** 只改分类和标签，不进编辑页；会同步到别的手机 */
    suspend fun setClassification(id: Long, category: String?, subcategory: String?, tags: List<String>) {
        val draft = RecipeDraft(category = category, subcategory = subcategory)
        dao.setClassification(id, draft.cleanCategory, draft.cleanSubcategory, RecipeTags.format(tags), System.currentTimeMillis())
    }

    /** 让 AI 分类时给它的选项：已有的大类、小类和标签 */
    suspend fun classifyOptions(): Pair<List<CategoryNode>, List<String>> = observeCategories().first() to observeTags().first()

    /** 还没分大类的菜谱 */
    suspend fun uncategorized(): List<Recipe> = dao.observeAll().first().filter { it.category.isNullOrBlank() }

    /** 所有用到这个大类的菜谱一起改名；新名字为空就是删除（菜谱变成未分类） */
    suspend fun renameCategory(old: String, newName: String) =
        dao.renameCategory(old, newName.trim().takeIf { it.isNotEmpty() }, System.currentTimeMillis())

    /** 新名字为空就是删除小类，菜谱还留在大类里 */
    suspend fun renameSubcategory(category: String, old: String, newName: String) =
        dao.renameSubcategory(category, old, newName.trim().takeIf { it.isNotEmpty() }, System.currentTimeMillis())

    /** 所有带这个标签的菜谱一起改；新名字为空就是删除，改成已有的标签就是合并 */
    suspend fun renameTag(old: String, newName: String) = db.withTransaction {
        val now = System.currentTimeMillis()
        dao.withTagLike(old).forEach { recipe ->
            RecipeTags.replace(recipe.tagList, old, newName)?.let { dao.setTags(recipe.id, RecipeTags.format(it), now) }
        }
    }

    /** 只改热量，不动用料和调料碗；会同步到别的手机 */
    suspend fun setCalories(id: Long, calories: Int?) = dao.setCalories(id, calories, System.currentTimeMillis())

    /** 做不了的菜不上菜单；会同步到别的手机 */
    suspend fun setHiddenFromMenu(id: Long, hidden: Boolean) = dao.setHiddenFromMenu(id, hidden, System.currentTimeMillis())

    /** 只改批注；空白就是删掉。会同步到别的手机 */
    suspend fun setNote(id: Long, note: String) =
        dao.setNote(id, note.trim().takeIf { it.isNotEmpty() }, System.currentTimeMillis())

    /** 只改 AI 评价；会同步到别的手机 */
    suspend fun setReview(id: Long, review: RecipeReview) =
        dao.setReview(id, review.toJson().toString(), System.currentTimeMillis())

    /** 只改 AI 估的步骤时长；会同步到别的手机 */
    suspend fun setStepTimes(id: Long, times: StepTimes) =
        dao.setStepTimes(id, times.toJson().toString(), System.currentTimeMillis())

    private suspend fun imagesOf(id: Long): Set<String> {
        val recipe = dao.get(id) ?: return emptySet()
        return (listOfNotNull(recipe.coverImage) + dao.getSteps(id).flatMap { it.images }).toSet()
    }

    // 问问 AI

    /** 全局对话里给 AI 看的所有菜谱：菜名、分类标签、用料、热量、上次做的日子 */
    suspend fun loadChatIndex(): List<ChatRecipeInfo> {
        val recipes = dao.observeAll().first()
        val ingredients = dao.observeIngredientNames().first().groupBy({ it.recipeId }, { it.name })
        val lastCooked = observeLastCooked().first()
        return recipes.map { r ->
            ChatRecipeInfo(
                id = r.id,
                title = r.title,
                category = listOfNotNull(r.category, r.subcategory).filter { it.isNotBlank() }.joinToString(" › ").ifEmpty { null },
                tags = r.tagList,
                ingredients = ingredients[r.id].orEmpty().distinct(),
                calories = r.calories,
                lastCooked = lastCooked[r.uid],
            )
        }
    }

    /** 全局对话里给 AI 看的计划 */
    suspend fun loadPlanForChat(): List<ChatPlanInfo> =
        planDao.observeAll().first().map { ChatPlanInfo(it.date, it.title, it.done) }

    // 调料碗

    /** 按规则重新自动生成调料碗，覆盖手动调整 */
    suspend fun regenerateBowls(recipeId: Long) = db.withTransaction {
        generateBowls(recipeId)
        dao.setBowlsManual(recipeId, false)
        dao.touch(recipeId, System.currentTimeMillis())
    }

    private suspend fun generateBowls(recipeId: Long) {
        val ingredients = dao.getIngredients(recipeId)
        val steps = dao.getSteps(recipeId)
        val generated = SauceBowlGenerator.generate(
            ingredients.map { SauceBowlGenerator.IngredientInput(it.name, it.amountText, it.kind) },
            steps.map { it.text },
            steps.map { it.timerSeconds },
        )
        dao.deleteBowls(recipeId)
        generated.forEachIndexed { index, bowl ->
            val bowlId = dao.insertBowl(SauceBowl(recipeId = recipeId, label = bowl.label, stepId = steps[bowl.stepIndex].id, order = index))
            bowl.items.forEach { item ->
                dao.insertBowlItem(SauceBowlItem(bowlId = bowlId, ingredientId = ingredients[item.ingredientIndex].id, amountText = item.amountText))
            }
        }
    }

    /** 保存手动调整的调料碗，之后不再被自动结果覆盖 */
    suspend fun saveBowls(recipeId: Long, bowls: List<BowlEdit>) = db.withTransaction {
        dao.deleteBowls(recipeId)
        bowls.forEachIndexed { index, bowl ->
            val bowlId = dao.insertBowl(SauceBowl(recipeId = recipeId, label = bowl.label, stepId = bowl.stepId, order = index))
            bowl.items.forEach { (ingredientId, amount) ->
                dao.insertBowlItem(SauceBowlItem(bowlId = bowlId, ingredientId = ingredientId, amountText = amount))
            }
        }
        dao.setBowlsManual(recipeId, true)
        dao.touch(recipeId, System.currentTimeMillis())
    }

    // 同步

    fun observeStamps(): Flow<List<RecipeStamp>> = dao.observeStamps()

    fun observeImagePaths(): Flow<List<String>> =
        dao.observeImageFields().map { fields -> fields.flatMap(StepImages::split).distinct() }

    /** 要上传的样子；已删除的菜谱只有标记，没有内容 */
    suspend fun loadForSync(uid: String): SyncedRecipe? {
        val recipe = dao.getByUid(uid) ?: return null
        val items = dao.getBowlItems(recipe.id)
        val full = RecipeFull(
            recipe,
            dao.getIngredients(recipe.id),
            dao.getSteps(recipe.id),
            dao.getBowls(recipe.id).map { b -> BowlFull(b, items.filter { it.bowlId == b.id }) },
        )
        return SyncedRecipe.from(full)
    }

    /** 用云端的版本整个替换本地这道菜（按 uid 对应），本地 id 不变 */
    suspend fun applyRemote(remote: SyncedRecipe) {
        val oldImages = dao.getByUid(remote.uid)?.let { imagesOf(it.id) } ?: emptySet()
        val id = db.withTransaction {
            val existing = dao.getByUid(remote.uid)
            val row = Recipe(
                id = existing?.id ?: 0,
                title = remote.title,
                coverImage = remote.coverImage,
                sourceUrl = remote.sourceUrl,
                servings = remote.servings,
                createdAt = remote.createdAt,
                bowlsManual = remote.bowlsManual,
                uid = remote.uid,
                updatedAt = remote.updatedAt,
                deleted = remote.deleted,
                calories = remote.calories,
                category = remote.category,
                subcategory = remote.subcategory,
                tags = RecipeTags.format(remote.tags),
                original = remote.original,
                note = remote.note,
                review = remote.review,
                stepTimes = remote.stepTimes,
                hiddenFromMenu = remote.hiddenFromMenu,
            )
            val recipeId = if (existing == null) dao.insert(row) else { dao.update(row); existing.id }

            dao.deleteBowls(recipeId)
            dao.deleteIngredients(recipeId)
            dao.deleteSteps(recipeId)
            if (remote.deleted) return@withTransaction recipeId
            val ingredientIds = remote.ingredients.mapIndexed { index, g ->
                dao.insertIngredient(Ingredient(recipeId = recipeId, name = g.name, amountText = g.amountText, kind = g.kind, order = index))
            }
            val stepIds = remote.steps.mapIndexed { index, s ->
                dao.insertStep(Step(recipeId = recipeId, order = index, text = s.text, images = s.images, timerSeconds = s.timerSeconds))
            }
            remote.bowls.forEachIndexed { index, bowl ->
                val bowlId = dao.insertBowl(
                    SauceBowl(recipeId = recipeId, label = bowl.label, stepId = bowl.stepIndex?.let { stepIds.getOrNull(it) }, order = index)
                )
                bowl.items.forEach { item ->
                    ingredientIds.getOrNull(item.ingredientIndex)?.let {
                        dao.insertBowlItem(SauceBowlItem(bowlId = bowlId, ingredientId = it, amountText = item.amountText))
                    }
                }
            }
            recipeId
        }
        (oldImages - imagesOf(id)).forEach { images.delete(it) }
    }

    // 今日菜单：就是今天的计划

    /** 过了半夜自动换成新一天的 */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeToday(): Flow<List<TodayRow>> = DayText.observeToday().flatMapLatest { planDao.observeDay(it) }

    private suspend fun todayPlanOf(recipeId: Long): MealPlan? {
        val recipe = dao.get(recipeId) ?: return null
        return planDao.get(MealPlan.uidOf(recipe.uid, DayText.today()))?.takeIf { !it.deleted }
    }

    suspend fun isInToday(recipeId: Long): Boolean = todayPlanOf(recipeId) != null

    /** 加入今日菜单就是排进今天的计划；已经在菜单里返回 false */
    suspend fun addToToday(recipeId: Long): Boolean = addToPlan(recipeId, DayText.today())

    suspend fun removeFromToday(recipeId: Long) {
        todayPlanOf(recipeId)?.let { planDao.markDeleted(it.uid, System.currentTimeMillis()) }
    }

    suspend fun clearToday() = planDao.markDayDeleted(DayText.today(), System.currentTimeMillis())

    /** 按给的顺序重排今天的菜，参数是计划的 uid */
    suspend fun reorderToday(uids: List<String>) = db.withTransaction {
        val now = System.currentTimeMillis()
        uids.forEachIndexed { index, uid -> planDao.setOrder(uid, index, now) }
    }

    /** 今日菜单里这道菜做到第几步；不在菜单里为 null */
    suspend fun currentStepOf(recipeId: Long): Int? = todayPlanOf(recipeId)?.currentStep

    suspend fun setCurrentStep(recipeId: Long, step: Int) {
        todayPlanOf(recipeId)?.let { planDao.setCurrentStep(it.uid, step, System.currentTimeMillis()) }
    }

    /** 标成做完时顺手记一笔今天做过；取消做完时把今天这笔也撤掉 */
    suspend fun setTodayDone(recipeId: Long, done: Boolean) = db.withTransaction {
        val plan = todayPlanOf(recipeId) ?: return@withTransaction
        planDao.setDone(plan.uid, done, System.currentTimeMillis())
        if (done) {
            logCooked(recipeId)
        } else {
            val uid = CookLog.uidOf(plan.recipeUid, DayText.today())
            if (cookLogDao.get(uid)?.deleted == false) deleteCookLog(uid)
        }
    }

    /**
     * 把之前排的菜挪到今天：原来那天的移出，备料勾选和做到第几步一起带过来。
     * 今天已经排了的只把原来那条移出
     */
    suspend fun moveToToday(uids: List<String>) = db.withTransaction {
        val today = DayText.today()
        val now = System.currentTimeMillis()
        uids.forEach { uid ->
            val plan = planDao.get(uid)?.takeIf { !it.deleted && it.date != today } ?: return@forEach
            planDao.markDeleted(uid, now)
            val todayUid = MealPlan.uidOf(plan.recipeUid, today)
            if (planDao.get(todayUid)?.deleted == false) return@forEach
            planDao.upsert(
                plan.copy(uid = todayUid, date = today, order = planDao.maxOrder(today) + 1, done = false, updatedAt = now)
            )
        }
    }

    // 做菜记录

    fun observeCookLog(): Flow<List<CookLogRow>> = cookLogDao.observeAll()

    /** 这道菜做过的日子，新的在前 */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeCookDates(recipeId: Long): Flow<List<String>> =
        dao.observe(recipeId).flatMapLatest { r ->
            if (r == null) flowOf(emptyList()) else cookLogDao.observeDates(r.uid)
        }

    /** 记一笔：这天做了这道菜。这天已经记过返回 false */
    /** 菜谱 uid → 最后一次做的日子 */
    fun observeLastCooked(): Flow<Map<String, String>> =
        cookLogDao.observeLastCooked().map { rows -> rows.associate { it.recipeUid to it.date } }

    suspend fun logCooked(recipeId: Long, date: String = DayText.today()): Boolean = db.withTransaction {
        val recipe = dao.get(recipeId) ?: return@withTransaction false
        val uid = CookLog.uidOf(recipe.uid, date)
        if (cookLogDao.get(uid)?.deleted == false) return@withTransaction false
        cookLogDao.upsert(CookLog(uid = uid, recipeUid = recipe.uid, title = recipe.title, date = date))
        true
    }

    suspend fun deleteCookLog(uid: String) = cookLogDao.markDeleted(uid, System.currentTimeMillis())

    fun observeCookLogStamps(): Flow<List<RecipeStamp>> = cookLogDao.observeStamps()

    suspend fun loadCookLogForSync(uid: String): CookLog? = cookLogDao.get(uid)

    suspend fun applyRemoteCookLog(remote: CookLog) = cookLogDao.upsert(remote)

    // 做菜计划

    fun observePlan(): Flow<List<PlanRow>> = planDao.observeAll()

    /** 这道菜排在哪些日子，早的在前 */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observePlanDates(recipeId: Long): Flow<List<String>> =
        dao.observe(recipeId).flatMapLatest { r ->
            if (r == null) flowOf(emptyList()) else planDao.observeDates(r.uid)
        }

    /** 把这道菜排到这天；这天已经排了返回 false */
    suspend fun addToPlan(recipeId: Long, date: String): Boolean = db.withTransaction {
        val recipe = dao.get(recipeId) ?: return@withTransaction false
        val uid = MealPlan.uidOf(recipe.uid, date)
        if (planDao.get(uid)?.deleted == false) return@withTransaction false
        planDao.upsert(MealPlan(uid = uid, recipeUid = recipe.uid, title = recipe.title, date = date, order = planDao.maxOrder(date) + 1))
        true
    }

    suspend fun removeFromPlan(uid: String) = planDao.markDeleted(uid, System.currentTimeMillis())

    /** 这道菜排在 [date] 那天的计划的 uid（不管排没排上） */
    suspend fun planUid(recipeId: Long, date: String): String? = dao.get(recipeId)?.uid?.let { MealPlan.uidOf(it, date) }

    suspend fun setPlanChecked(uid: String, checked: Set<String>) =
        planDao.setChecked(uid, checked.sorted().joinToString(","), System.currentTimeMillis())

    fun observePlanStamps(): Flow<List<RecipeStamp>> = planDao.observeStamps()

    /** 要上传的样子；勾选项换成按下标的写法，对方手机才认得 */
    suspend fun loadPlanForSync(uid: String): SyncedPlanEntry? {
        val plan = planDao.get(uid) ?: return null
        val full = dao.getByUid(plan.recipeUid)?.let { loadFull(it.id) }
        return SyncedPlanEntry(
            uid = plan.uid,
            recipeUid = plan.recipeUid,
            title = plan.title,
            date = plan.date,
            checked = parseChecked(plan.checked)
                .mapNotNull { TodayKeys.toPortable(it, full?.ingredients.orEmpty().map { g -> g.id }, full?.bowls.orEmpty().map { b -> b.bowl.id }) }
                .sorted(),
            order = plan.order,
            currentStep = plan.currentStep,
            done = plan.done,
            updatedAt = plan.updatedAt,
            deleted = plan.deleted,
        )
    }

    /**
     * 用云端的版本替换本地这一条；这道菜还没同步过来时勾选项先丢掉。
     * 旧版本传上来的没有顺序、步骤和做完，这几样留着本地的
     */
    suspend fun applyRemotePlan(remote: SyncedPlanEntry) {
        val local = planDao.get(remote.uid)
        val full = dao.getByUid(remote.recipeUid)?.let { loadFull(it.id) }
        val checked = remote.checked.mapNotNull {
            TodayKeys.fromPortable(it, full?.ingredients.orEmpty().map { g -> g.id }, full?.bowls.orEmpty().map { b -> b.bowl.id })
        }
        planDao.upsert(
            MealPlan(
                uid = remote.uid,
                recipeUid = remote.recipeUid,
                title = remote.title,
                date = remote.date,
                checked = checked.sorted().joinToString(","),
                order = remote.order ?: local?.order ?: 0,
                currentStep = remote.currentStep ?: local?.currentStep ?: 0,
                done = remote.done ?: local?.done ?: false,
                updatedAt = remote.updatedAt,
                deleted = remote.deleted,
            )
        )
    }
}

fun parseChecked(value: String): Set<String> =
    value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
