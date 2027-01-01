package local.distributedlod;

import com.mojang.logging.LogUtils;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;

/** Entry point: preserves fail-closed -Ddlod.lab gating when set, and activates normally otherwise. */
@Mod("distributedlod")
public final class DistributedLod {
    public DistributedLod(IEventBus bus, ModContainer container) {
        DlodConfig.register(container);
        String explicitLab = System.getProperty("dlod.lab");
        if (explicitLab != null) {
            LabMode mode = LabMode.resolve(System.getProperties(), FMLEnvironment.dist.isClient(), FMLPaths.GAMEDIR.get());
            if (!mode.enabled()) {
                LogUtils.getLogger().info("DLOD_INACTIVE reason={}; no lab listeners, tasks or DH setting overrides registered", mode.reason());
                return;
            }
            LogUtils.getLogger().warn("DLOD_LAB_ENABLED role={}; disposable test worlds only", mode.role().id);
            new LabRuntime(bus, mode);
            return;
        }
        LabMode prod = LabMode.production(FMLEnvironment.dist.isClient());
        LogUtils.getLogger().info("DLOD_ENABLED role={} mode=production", prod.role().id);
        new LabRuntime(bus, prod);
    }
}
