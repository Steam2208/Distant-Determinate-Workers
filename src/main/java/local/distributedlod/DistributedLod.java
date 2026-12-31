package local.distributedlod;

import com.mojang.logging.LogUtils;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;

/** Safe entry point. Installing the JAR alone must not activate the experiment. */
@Mod("distributedlod")
public final class DistributedLod {
    public DistributedLod(IEventBus bus) {
        LabMode mode = LabMode.resolve(System.getProperties(), FMLEnvironment.dist.isClient(), FMLPaths.GAMEDIR.get());
        if (!mode.enabled()) {
            LogUtils.getLogger().info("DLOD_INACTIVE reason={}; no lab listeners, tasks or DH setting overrides registered", mode.reason());
            return;
        }
        LogUtils.getLogger().warn("DLOD_LAB_ENABLED role={}; disposable test worlds only", mode.role().id);
        new LabRuntime(bus, mode);
    }
}
